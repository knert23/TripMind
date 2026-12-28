"""Opt-in single TripMind search with first/repeat walk; no direct provider calls."""
import argparse
from datetime import date, datetime, timedelta
from decimal import Decimal, localcontext
from html import escape
import json
import os
from pathlib import Path
import re
import stat
import time
import sys
from uuid import UUID
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from check_live_prices import CheckError, audit, fetch, number, require, submit_one


WALK_TIMEOUT_SECONDS = 60  # Places, routing, forecast, and snapshot persistence are sequential.
ATTEMPTS = ("SEARCHAPI_FLIGHTS_OUTBOUND", "SEARCHAPI_FLIGHTS_RETURN", "SEARCHAPI_HOTELS",
            "SEARCHAPI_AIRBNB", "FRANKFURTER_RATE", "GEOAPIFY_PLACES", "GEOAPIFY_PLACE_DETAILS",
            "GEOAPIFY_ROUTING", "OPEN_METEO_FORECAST")
MARKER = re.compile(rb"PROVIDER_ATTEMPT ([A-Z_]+) ([1-9][0-9]{0,5})")


def audit_counters(path):
    time.sleep(0.12)
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as stream:
        metadata = os.fstat(stream.fileno())
        require(stat.S_ISREG(metadata.st_mode) and metadata.st_uid == os.getuid()
                and not metadata.st_mode & 0o077, "Provider audit must be a private regular file")
        data = stream.read(1024 * 1024 + 1)
        require(len(data) <= 1024 * 1024, "Provider audit exceeded size limit")
    counts = dict.fromkeys(ATTEMPTS, 0)
    for line in data[:data.rfind(b"\n") + 1].splitlines():
        match = MARKER.fullmatch(line)
        if match:
            label = match[1].decode("ascii")
            if label in counts:
                counts[label] += 1
    return counts


def point(value):
    require(isinstance(value, list) and len(value) == 2, "Invalid walk coordinate")
    x, y = map(number, value)
    require(-180 <= x <= 180 and -90 <= y <= 90, "Invalid walk coordinate")
    return [str(x), str(y)]


def write_walk_svg(path, stops, coords, lines, first_report):
    """Write a static schematic, never a raw response or a UI screenshot."""
    line_points = [[point(position) for position in line] for line in lines]
    all_points = [pair for line in line_points for pair in line] + coords
    if all_points:
        xs, ys = [list(map(float, axis)) for axis in zip(*all_points)]
        left, bottom, right, top = min(xs), min(ys), max(xs), max(ys)
    else:
        left = bottom = right = top = 0
    scale = min(710 / max(1e-7, right-left), 350 / max(1e-7, top-bottom))

    def xy(pair):
        return (45 + (float(pair[0])-left)*scale, 430 - (float(pair[1])-bottom)*scale)

    labels = []
    for no, stop in enumerate(stops, 1):
        label = stop.get("name")
        if (not isinstance(label, str) or not re.fullmatch(r"[\w .,'’()&-]{1,100}", label)
                or re.search(r"[0-9a-fA-F-]{24,}", label)):
            label = "Название недоступно"
        labels.append(f"{no}. {escape(label)}")
    detail = ["Геометрия не получена"] if not lines else [
        f'{first_report["distanceMeters"]} м · {first_report["walkingSeconds"]} с']
    detail.extend(f'{day["date"]}: {day["minCelsius"]} … {day["maxCelsius"]} °C'
                  for day in first_report["weather"])
    detail += labels + ["Маршрут: Geoapify · © участники OpenStreetMap"] if lines else labels
    if first_report["weather"]:
        detail.append("Прогноз: Open-Meteo")
    height = 480 + 24 * len(detail)
    svg = [f'<svg xmlns="http://www.w3.org/2000/svg" width="800" height="{height}" viewBox="0 0 800 {height}">',
           '<rect width="100%" height="100%" fill="#f7fafc"/>',
           '<text x="32" y="42" font-family="sans-serif" font-size="22">Стамбул: схема по первому ответу, не скриншот UI</text>']
    for line in line_points:
        pixels = " ".join(f"{x:.2f},{y:.2f}" for x,y in map(xy,line))
        svg.append(f'<polyline points="{pixels}" fill="none" stroke="#125690" stroke-width="4"/>')
    for no, pair in enumerate(coords, 1):
        x,y = xy(pair)
        svg.append(f'<circle cx="{x:.2f}" cy="{y:.2f}" r="11" fill="#164e63"/>')
        svg.append(f'<text x="{x:.2f}" y="{y+4:.2f}" fill="white" text-anchor="middle" font-family="sans-serif" font-size="11">{no}</text>')
    for row, label in enumerate(detail):
        svg.append(f'<text x="32" y="{475+24*row}" font-family="sans-serif" font-size="15">{label}</text>')
    svg.append("</svg>")
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600),
                   "w", encoding="utf-8") as stream:
        stream.write("\n".join(svg))
        stream.flush()
        os.fsync(stream.fileno())


def open_walk(result, opener, write, origin, today, measure=lambda phase: None, evidence_svg=None, on_first=lambda report: None):
    for rank, option in enumerate(result.get("options", []), 1):
        stay = option.get("stay")
        if not stay or option.get("price", {}).get("status") != "COMPLETE":
            continue
        arrival = date.fromisoformat(stay["checkIn"])
        leaving = date.fromisoformat(stay["checkOut"])
        if leaving <= today or arrival > today + timedelta(days=15):
            continue
        search_id, option_id = str(UUID(result["id"])), str(UUID(option["id"]))
        path = f"/searches/{search_id}/options/{option_id}/walks"
        first, _ = fetch(opener, origin, path, "POST", headers=write, expected=201, timeout=WALK_TIMEOUT_SECONDS)
        measure("afterFirstWalk")
        require(first.get("optionId") == option_id and UUID(first["id"]),
                "First response did not identify the requested walk")
        stops = first["stops"]
        distinct = {s["placeId"] for s in stops}
        coords = [point(s["position"]) for s in stops]
        line = first.get("geometry")
        lines = []
        shape, distance, seconds = None, None, None
        if line and line.get("type") in {"LineString", "MultiLineString"}:
            lines = [line["coordinates"]] if line["type"] == "LineString" else line["coordinates"]
            require(bool(lines) and all(len(line) >= 2 for line in lines), "Invalid walk geometry")
            ends = [point(lines[0][0]), point(lines[-1][-1])]
            shape = {"type": line["type"], "vertexCount": sum(map(len, lines)), "endpoints": ends}
            distance, seconds = number(first["distanceMeters"]), number(first["walkingSeconds"])
            require(distance > 0 and seconds > 0, "Nonpositive walking totals")
        weather = []
        for entry in first["weather"]:
            day = date.fromisoformat(entry["date"])
            low, high = number(entry["minCelsius"]), number(entry["maxCelsius"])
            require(arrival <= day <= leaving and low <= high, "Forecast is outside the stay or malformed")
            weather.append({"date": day.isoformat(), "minCelsius": str(low), "maxCelsius": str(high)})
        selected = ([coords[0], coords[next(i for i, s in enumerate(stops) if s["placeId"] != stops[0]["placeId"])]]
                    if len(distinct) >= 2 else coords[:1])
        report = {"status": "COMPLETE_REST_EVIDENCE" if len(distinct) >= 2 and shape and weather else "PARTIAL",
                "optionRank": rank, "checkIn": arrival.isoformat(), "checkOut": leaving.isoformat(),
                "localStatuses": [201], "sameIdAndSnapshot": None, "distinctStops": len(distinct),
                "stopCoordinatesLonLat": selected, "geometry": shape,
                "distanceMeters": str(distance) if distance is not None else None,
                "walkingSeconds": str(seconds) if seconds is not None else None, "weather": weather,
                "externalRoutingCount": "not measured by REST", "mapScreenshot": "not collected by CLI"}
        on_first(dict(report))
        if evidence_svg is not None:
            write_walk_svg(evidence_svg, stops, coords, lines, report)
            report["firstWalkSchematicSaved"] = True
            on_first(dict(report))
        second, _ = fetch(opener, origin, path, "POST", headers=write, expected=200, timeout=WALK_TIMEOUT_SECONDS)
        measure("afterRepeatWalk")
        report.update(localStatuses=[201, 200], sameIdAndSnapshot=(first == second))
        on_first(dict(report))
        require(first == second, "Reopening changed the walk identity or snapshot")
        return report
    return {"status": "NO_COMPLETE_CARD_IN_FORECAST_WINDOW"}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--local-origin", required=True)
    p.add_argument("--from-date", required=True, type=date.fromisoformat)
    p.add_argument("--return-date", required=True, type=date.fromisoformat)
    p.add_argument("--budget", required=True, type=int)
    p.add_argument("--currency", required=True, choices=["USD", "RUB", "EUR", "TRY"])
    p.add_argument("--confirm-one-live-search", action="store_true")
    p.add_argument("--audit-file", type=Path, help="Private local provider attempt markers")
    p.add_argument("--walk-evidence-svg", type=Path,
                   help="New local SVG path for the first successful walk; never overwritten")
    args = p.parse_args()
    evidence = {}
    try:
        today = datetime.now(ZoneInfo("Europe/Istanbul")).date()
        require(args.confirm_one_live_search, "Explicit --confirm-one-live-search is required")
        require(today < args.from_date <= today + timedelta(days=14), "Outbound must be inside Istanbul forecast window")
        require(0 < (args.return_date - args.from_date).days <= 21 and 0 < args.budget < 1_000_000_000,
                "Invalid dates or budget")
        if args.walk_evidence_svg:
            require(args.walk_evidence_svg.suffix.lower() == ".svg"
                    and not os.path.lexists(args.walk_evidence_svg)
                    and args.walk_evidence_svg.parent.is_dir()
                    and os.access(args.walk_evidence_svg.parent, os.W_OK),
                    "Expected a new SVG path in an existing writable directory")
        budget = Decimal(args.budget)

        def measure(phase):
            if args.audit_file:
                snapshots = evidence.setdefault("localProviderMarkers", {})
                try:
                    counters = audit_counters(args.audit_file)
                except (OSError, CheckError):
                    if phase == "beforeSearch":
                        raise CheckError("Provider audit file is unavailable or not private") from None
                    snapshots[phase] = "not measured"
                    return
                snapshots[phase] = counters
                if phase == "afterRepeatWalk" and isinstance(snapshots.get("afterFirstWalk"), dict):
                    delta = counters["GEOAPIFY_ROUTING"] - snapshots["afterFirstWalk"]["GEOAPIFY_ROUTING"]
                    snapshots["repeatRoutingDelta"] = delta if delta >= 0 else "not measured"

        def collect(result, opener, write):
            measure("afterSearch")
            with localcontext() as context:
                context.prec = 160
                evidence["prices"] = audit(result, args.from_date, args.return_date, budget, args.currency)
            evidence["walk"] = open_walk(result, opener, write, args.local_origin, today, measure,
                                         args.walk_evidence_svg, lambda report: evidence.update(walk=report))

        measure("beforeSearch")
        _, polls = submit_one(args.local_origin, args.from_date, args.return_date, budget, args.currency,
                              on_terminal=collect)
        evidence.update({"status": "OPERATOR_DECLARED_LIVE_NOT_PROVEN_BY_REST", "localStatusPolls": polls,
                         "outboundDate": args.from_date.isoformat(), "returnDate": args.return_date.isoformat(),
                         "currency": args.currency, "budget": args.budget, "externalRequestCount": "not measured"})
        print(json.dumps(evidence, ensure_ascii=False, indent=2))
        return 0
    except CheckError as error:
        evidence["error"] = str(error)
    except (ValueError, KeyError, IndexError, TypeError, OSError, AttributeError, ArithmeticError, ZoneInfoNotFoundError):
        evidence["error"] = "Invalid or missing structured data; no raw response logged"
    print(json.dumps(evidence, ensure_ascii=False, indent=2))
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
