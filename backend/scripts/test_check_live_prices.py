"""Synthetic T29 input and a local-only dev REST stand-in."""
import copy
from datetime import date
from decimal import Decimal
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import threading
import unittest

from check_live_prices import CheckError, audit, submit_one

OUT = date(2027, 6, 10)
RETURN = date(2027, 6, 17)
CONVERSATION = "52ef6778-454f-489d-91d3-24dc27b130ff"
SEARCH = "d7b05867-d4ec-4a7b-9d0f-1159806bc74f"


def fixture():
    def segment(number, start, end, depart, arrive, departure_zone, arrival_zone):
        return {"number": number, "from": start, "to": end, "departure": depart, "arrival": arrive,
                "departureTimeZone": departure_zone, "arrivalTimeZone": arrival_zone}
    return {"id": SEARCH, "conversationId": CONVERSATION, "status": "COMPLETED", "warnings": [],
            "options": [{"checkedAt": "2026-12-20T19:30:00Z", "sources": ["Google Flights", "Google Hotels"],
                        "outbound": [segment("PC 387", "VKO", "SAW", "2027-06-10T04:00:00", "2027-06-10T08:10:00",
                                             "Europe/Moscow", "Europe/Istanbul")],
                        "inbound": [segment("PC 386", "SAW", "VKO", "2027-06-17T22:40:00", "2027-06-18T02:55:00",
                                             "Europe/Istanbul", "Europe/Moscow")],
                        "stay": {"type":"HOTEL", "checkIn":"2027-06-10", "checkOut":"2027-06-17", "nights":7},
                        "price": {"status":"COMPLETE", "exchangeRates": [],
                                  "originalRoundTrip": {"amount":771,"currency":"USD"},
                                  "originalStay":{"amount":179,"currency":"USD"},
                                  "roundTrip":{"amount":771,"currency":"USD"},
                                  "stay":{"amount":179,"currency":"USD"},
                                  "total":{"amount":950,"currency":"USD"}}}]}


class PriceAuditTest(unittest.TestCase):
    def test_fixture_exact_and_partial(self):
        result = fixture()
        report = audit(result, OUT, RETURN, Decimal("950.00"), "USD")
        self.assertEqual(1, report["completeTotalsVerified"])
        self.assertEqual(0, report["cards"][0]["differenceCents"])
        self.assertEqual("2027-06-18", report["cards"][0]["homeArrivalDay"])
        self.assertEqual(7, report["cards"][0]["nights"])
        partial = copy.deepcopy(result)
        partial["status"] = "PARTIAL"
        partial_price = partial["options"][0]["price"]
        partial_price["status"] = "PARTIAL"
        del partial_price["total"]
        report = audit(partial, OUT, RETURN, Decimal("950.00"), "USD")
        self.assertEqual(0, report["completeTotalsVerified"])
        self.assertNotIn("total", report["cards"][0])
        self.assertIn("originalStay", report["cards"][0]["originalParts"])

    def test_rejects_overnight_repricing_wrong_total_and_wrong_fx(self):
        for change in ("nights", "amount", "currency"):
            broken = fixture()
            if change == "nights":
                broken["options"][0]["stay"]["checkOut"] = "2027-06-18"
            elif change == "amount":
                broken["options"][0]["price"]["total"]["amount"] = Decimal("949.99")
            else:
                broken["options"][0]["price"]["originalStay"]["currency"] = "EUR"
            with self.subTest(change=change), self.assertRaises(CheckError):
                audit(broken, OUT, RETURN, Decimal("950.00"), "USD")

    def test_loopback_issues_one_search_only_and_does_not_follow_redirects(self):
        calls = []
        redirect = threading.Event()

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                calls.append(("GET", self.path))
                if self.path.endswith("/me") and not redirect.is_set():
                    self.respond(401, {}, {"Set-Cookie":"JSESSIONID=SYNTHETIC; Path=/",
                                           "X-CSRF-Token":"SYNTHETIC_TEST_TOKEN"})
                elif self.path.endswith("/me"):
                    self.respond(302, {}, {"Location":"/do-not-follow"})
                elif self.path.endswith(SEARCH):
                    self.respond(200, {**fixture(), "status": "PENDING"} if calls.count(("GET", self.path)) == 1 else fixture())
                else:
                    self.respond(404, {})

            def do_POST(self):
                calls.append(("POST", self.path))
                if self.headers.get("X-CSRF-Token") != "SYNTHETIC_TEST_TOKEN" or "JSESSIONID=SYNTHETIC" not in self.headers.get("Cookie", ""):
                    self.respond(403, {})
                elif self.path.endswith("/conversations"):
                    self.respond(201, {"id": CONVERSATION})
                elif self.path.endswith("/searches") and self.headers.get("Idempotency-Key"):
                    data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                    if data["criteria"]["stayTypes"] != ["HOTEL", "APARTMENT"]:
                        self.respond(400, {})
                    else:
                        self.respond(202, {"id": SEARCH})
                else:
                    self.respond(404, {})

            def respond(self, status, value, headers=None):
                body = json.dumps(value).encode()
                self.send_response(status)
                for key, val in (headers or {}).items():
                    self.send_header(key, val)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                origin = f"http://127.0.0.1:{server.server_port}"
                result, polls = submit_one(origin, OUT, RETURN, Decimal("950"), "USD", poll_seconds=3)
                self.assertEqual(2, polls)
                self.assertEqual(1, calls.count(("POST", "/api/v1/searches")))
                report = audit(result, OUT, RETURN, Decimal("950"), "USD")
                self.assertNotIn("SYNTHETIC", json.dumps(report))
                redirect.set()
                with self.assertRaises(CheckError):
                    submit_one(origin, OUT, RETURN, Decimal("950"), "USD", poll_seconds=3)
                self.assertNotIn(("GET", "/do-not-follow"), calls)
            finally:
                server.shutdown()
                thread.join(timeout=3)


if __name__ == "__main__":
    unittest.main()
