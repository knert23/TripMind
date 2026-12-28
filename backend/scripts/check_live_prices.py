#!/usr/bin/env python3
"""Read-only report validation, or explicitly request one search from local dev Spring."""
import argparse
from datetime import date, datetime
from decimal import Decimal, ROUND_HALF_UP, localcontext
from http.cookiejar import CookieJar
import json
from pathlib import Path
import re
import sys
import time
from urllib.error import HTTPError, URLError
from urllib.request import (
    HTTPCookieProcessor, HTTPRedirectHandler, ProxyHandler, Request, build_opener
)
from uuid import UUID, uuid4
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

ORIGIN_AIRPORTS = {"SVO", "DME", "VKO", "ZIA"}
DESTINATION_AIRPORTS = {"IST", "SAW"}
ALLOWED_SOURCES = {"Google Flights", "Google Hotels", "Airbnb", "Frankfurter", "SearchAPI.io"}
TERMINAL = {"COMPLETED", "PARTIAL", "FAILED"}
CENT = Decimal("0.01")
MAX_BODY = 1024 * 1024
UTC = re.compile(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?Z")
LOCAL = re.compile(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d")


class CheckError(Exception):
    """Only constant/safe messages: never include response bodies, URLs, cookies or headers."""


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def require(condition, label):
    if not condition:
        raise CheckError(label)


def payload(data):
    if len(data) > MAX_BODY:
        raise CheckError("Response exceeds the audit size limit")
    result = json.loads(data, parse_float=Decimal)
    require(isinstance(result, dict), "Expected a JSON object")
    return result


def fetch(opener, origin, path, method="GET", body=None, headers=None, expected=200, *, timeout=5):
    request = Request(origin + "/api/v1" + path,
                      data=json.dumps(body).encode() if body is not None else None,
                      headers={"Accept": "application/json", **(headers or {})}, method=method)
    response = None
    try:
        try:
            response = opener.open(request, timeout=timeout)
        except HTTPError as error:
            response = error
        with response:
            require(response.code == expected, f"Application returned HTTP {response.code}; expected {expected}")
            return payload(response.read(MAX_BODY + 1)), response.headers
    except (URLError, TimeoutError, OSError) as exc:
        raise CheckError("Local application is not reachable; do not retry blindly") from None


def submit_one(origin, outbound, returned, budget, currency, poll_seconds=25, on_terminal=None):
    require(re.fullmatch(r"http://127\.0\.0\.1:\d{1,5}", origin), "Use http://127.0.0.1:PORT only")
    port = int(origin.rsplit(":", 1)[1])
    require(0 < port < 65536, "Invalid local port")
    opener = build_opener(ProxyHandler({}), HTTPCookieProcessor(CookieJar()), NoRedirect())
    _, headers = fetch(opener, origin, "/me", expected=401)
    csrf = headers.get("X-CSRF-Token")
    require(bool(csrf), "The local dev endpoint did not issue a guest CSRF token")
    write = {"X-CSRF-Token": csrf, "Content-Type": "application/json"}
    conversation, _ = fetch(opener, origin, "/conversations", "POST", headers=write, expected=201)
    conversation_id = str(UUID(conversation["id"]))
    criteria = {
        "originCityId": "RU:MOW", "destinationCityId": "TR:IST", "adults": 2,
        "outboundDate": outbound.isoformat(), "returnDate": returned.isoformat(),
        "budget": {"amount": int(budget) if budget == int(budget) else format(budget, "f"),
                   "currency": currency},
        "stayTypes": ["HOTEL", "APARTMENT"], "interests": []
    }
    # The live audit accepts a whole-unit budget, avoiding binary float serialization.
    require(isinstance(criteria["budget"]["amount"], int), "Use a whole-unit budget for the live audit")
    query = {"mode": "SEARCH", "conversationId": conversation_id, "criteria": criteria}
    receipt, _ = fetch(opener, origin, "/searches", "POST", query,
                       {**write, "Idempotency-Key": str(uuid4())}, expected=202)
    search_id = str(UUID(receipt["id"]))
    deadline = time.monotonic() + poll_seconds
    poll_count = 0
    while time.monotonic() < deadline:
        result, _ = fetch(opener, origin, "/searches/" + search_id)
        poll_count += 1
        require(result.get("id") == search_id and result.get("conversationId") == conversation_id,
                "Search result does not match receipt")
        if result.get("status") in TERMINAL:
            if on_terminal is not None:
                on_terminal(result, opener, write)
            return result, poll_count
        time.sleep(0.55)
    raise CheckError("Search has no terminal result yet; do not submit another search")


def number(value):
    require(isinstance(value, (Decimal, int)) and not isinstance(value, bool), "Expected an exact JSON number")
    result = Decimal(value)
    require(result.is_finite() and result >= 0 and result.adjusted() < 25 and -128 <= result.as_tuple().exponent <= 128, "Invalid price or FX number")
    return result


def money(obj):
    require(isinstance(obj, dict) and re.fullmatch(r"[A-Z]{3}", obj.get("currency", "")), "Invalid currency")
    return number(obj.get("amount")), obj["currency"]


def flight_time(segment, field):
    value = segment.get(field, "")
    require(isinstance(value, str) and LOCAL.fullmatch(value), "Invalid local flight date/time")
    zone = segment.get(field + "TimeZone", "")
    require(isinstance(zone, str) and re.fullmatch(r"[A-Za-z_]+(?:/[A-Za-z0-9_+\-]+)+", zone),
            "Missing IANA flight time zone")
    return datetime.fromisoformat(value).replace(tzinfo=ZoneInfo(zone))


def flight_ends(legs, first_group, last_group):
    require(isinstance(legs, list) and bool(legs), "Flight leg must include segments")
    require(legs[0].get("from") in first_group and legs[-1].get("to") in last_group, "Wrong airport for flight leg")
    for index, seg in enumerate(legs):
        depart = flight_time(seg, "departure")
        arrive = flight_time(seg, "arrival")
        require(arrive.timestamp() > depart.timestamp(), "Flight arrival is earlier than departure")
        if index:
            require(legs[index - 1].get("to") == seg.get("from"), "Flight connection is not contiguous")
            require(depart.timestamp() >= flight_time(legs[index - 1], "arrival").timestamp(),
                    "Flight connection is out of chronological order")
    return flight_time(legs[0], "departure").date(), flight_time(legs[-1], "arrival").date()


def audit(result, outbound, returned, budget, currency):
    status = result.get("status")
    require(status in TERMINAL, "Expected a terminal application status")
    rows = result.get("options")
    require(isinstance(rows, list) and len(rows) <= 3, "Too many options")
    observed = set()
    summaries = []
    full_verified = 0
    for row in rows:
        stamp = row.get("checkedAt", "")
        require(isinstance(stamp, str) and UTC.fullmatch(stamp), "Missing card UTC check timestamp")
        rates_by_pair = {}
        price = row["price"]
        for info in price["exchangeRates"]:
            before, after, when = info["from"], info["to"], info["on"]
            require(re.fullmatch(r"[A-Z]{3}", before) and re.fullmatch(r"[A-Z]{3}", after), "Invalid FX codes")
            rate = number(info["rate"])
            require(rate > 0 and before != after and (before, after) not in rates_by_pair,
                    "FX rate missing or duplicated")
            require(date.fromisoformat(when) <= datetime.fromisoformat(stamp).date(), "FX observation from the future")
            rates_by_pair[(before, after)] = rate
            observed.add((before, after, when, str(rate)))

        sources = row.get("sources", [])
        require(isinstance(sources, list) and len(sources) == len(set(sources))
                and set(sources).issubset(ALLOWED_SOURCES), "Unexpected source labels")
        out_segments, back_segments = row.get("outbound"), row.get("inbound")
        has_flight = out_segments is not None or back_segments is not None
        stay = row.get("stay")
        item = {"sourceLabels": sources, "checkedAt": stamp}
        if has_flight:
            out_day, arrival_day = flight_ends(out_segments, ORIGIN_AIRPORTS, DESTINATION_AIRPORTS)
            back_day, home_day = flight_ends(back_segments, DESTINATION_AIRPORTS, ORIGIN_AIRPORTS)
            require(out_day == outbound and back_day == returned, "Wrong local departure date")
            item.update({"homeArrivalDay": home_day.isoformat(),
                         "outboundNumbers": [safe_flight(seg["number"]) for seg in out_segments],
                         "returnNumbers": [safe_flight(seg["number"]) for seg in back_segments],
                         "outboundLocal": [out_segments[0]["departure"], out_segments[-1]["arrival"]],
                         "returnLocal": [back_segments[0]["departure"], back_segments[-1]["arrival"]]})
        if stay:
            kind = stay.get("type")
            require(kind in {"HOTEL", "APARTMENT"}, "Unknown stay category")
            item["stayType"] = kind
            if has_flight:
                require(date.fromisoformat(stay["checkIn"]) == arrival_day and date.fromisoformat(stay["checkOut"]) == back_day,
                        "Stay period does not follow arrival and return departure")
                require(stay["nights"] == (back_day - arrival_day).days > 0, "Wrong number of nights")
            item["nights"] = stay["nights"]

        item["priceStatus"] = price.get("status")
        for original in ("originalRoundTrip", "originalStay"):
            if original in price:
                orig_amount, orig_currency = money(price[original])
                item.setdefault("originalParts", {})[original] = {
                    "amount": str(orig_amount), "currency": orig_currency}
        if price.get("status") == "COMPLETE":
            require(has_flight and bool(stay) and "Google Flights" in sources
                    and ("Airbnb" if stay["type"] == "APARTMENT" else "Google Hotels") in sources,
                    "A complete quote lacks itinerary or source evidence")
            amounts = []
            for original, display in (("originalRoundTrip", "roundTrip"), ("originalStay", "stay")):
                orig_amount, orig_currency = money(price[original])
                display_amount, display_currency = money(price[display])
                require(display_currency == currency, "Component not in budget currency")
                rate = Decimal(1) if orig_currency == currency else rates_by_pair.get((orig_currency, currency))
                require(rate is not None, "Missing FX observation for a converted component")
                require((orig_amount * rate).quantize(CENT, rounding=ROUND_HALF_UP) == display_amount,
                        "Manual conversion does not match displayed component")
                amounts.append(display_amount)
            total, total_currency = money(price["total"])
            require(total_currency == currency and total <= budget, "Quote outside requested budget")
            require(sum(amounts) == total, "Displayed amounts do not add to total")
            item["parts"] = [str(part) for part in amounts]
            item["total"] = str(total)
            item["differenceCents"] = 0
            full_verified += 1
        else:
            require(price.get("status") == "PARTIAL" and "total" not in price,
                    "Unverified quote must not expose a total")
        summaries.append(item)
    warnings = []
    for warning in result.get("warnings", []):
        code = warning.get("code", "")
        if isinstance(code, str) and re.fullmatch(r"[A-Z][A-Z0-9_]{1,60}", code):
            warnings.append(code)
    projected = {"terminalStatus": status, "completeTotalsVerified": full_verified,
                 "cards": summaries, "warnings": warnings,
                 "fxObservationsInCards": [list(row) for row in sorted(observed)]}
    if "nearestTotal" in result:
        nearest, nearest_currency = money(result["nearestTotal"])
        require(nearest_currency == currency and nearest > budget, "Nearest price is not outside the budget")
        projected["nearestTotalOutsideBudget"] = str(nearest)
    return projected


def safe_flight(value):
    require(isinstance(value, str) and re.fullmatch(r"[A-Za-z0-9 -]{1,24}", value), "Invalid flight number")
    return value


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--from-date", required=True, type=date.fromisoformat)
    p.add_argument("--return-date", required=True, type=date.fromisoformat)
    p.add_argument("--budget", required=True, type=Decimal)
    p.add_argument("--currency", required=True, choices=["USD", "RUB", "EUR", "TRY"])
    mode = p.add_mutually_exclusive_group(required=True)
    mode.add_argument("--fixture", type=Path, help="Local, already captured SearchResult JSON; no network")
    mode.add_argument("--local-origin", help="Local live Spring HTTP origin")
    p.add_argument("--confirm-one-live-search", action="store_true",
                   help="Permit precisely one local POST which may call paid providers")
    args = p.parse_args()
    try:
        require(args.budget.is_finite() and 0 < args.budget < Decimal("1000000000"),
                "Use a positive budget below one billion")
        require(0 < (args.return_date - args.from_date).days <= 21, "Use a trip of 1–21 nights")
        if args.fixture:
            with args.fixture.open("rb") as file:
                result = payload(file.read(MAX_BODY + 1))
            poll_count = None
            evidence = "FIXTURE_ONLY"
        else:
            require(args.confirm_one_live_search, "Live run requires explicit --confirm-one-live-search")
            require(args.budget == int(args.budget), "Use a whole-unit budget for the live audit")
            require(args.from_date > date.today(), "Live outbound date must be in the future")
            result, poll_count = submit_one(args.local_origin, args.from_date, args.return_date, args.budget, args.currency)
            evidence = "LIVE_DECLARED_NOT_PROVEN_BY_REST"
        with localcontext() as arithmetic:
            arithmetic.prec = 160
            report = audit(result, args.from_date, args.return_date, args.budget, args.currency)
        report.update({"evidence": evidence, "outboundDate": args.from_date.isoformat(),
                       "returnDate": args.return_date.isoformat(), "budget": str(args.budget),
                       "currency": args.currency, "localStatusPolls": poll_count,
                       "externalRequestCount": "not exposed by REST"})
        print(json.dumps(report, ensure_ascii=False, indent=2))
        return 0
    except CheckError as error:
        print(f"Audit stopped: {error}", file=sys.stderr)
        return 1
    except (OSError, ValueError, KeyError, TypeError, AttributeError, IndexError, ArithmeticError, ZoneInfoNotFoundError):
        print("Audit stopped: missing or invalid structured data; raw response was not logged", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
