#!/usr/bin/env python3
"""Flight-search skill script. Runs inside a Daytona sandbox (or locally). Standard library only.

Prints one JSON object: {"source": "serpapi"|"sample", "options": [...], "error": null|str}
Each option: {"price", "currency", "airlines", "depart", "arrive", "duration_min", "stops"}
"""
import argparse
import hashlib
import json
import os
import sys
import urllib.parse
import urllib.request

# Rough units per 1 USD, used only to shape SAMPLE prices.
SAMPLE_RATES = {"USD": 1, "SGD": 1.34, "JPY": 152, "KRW": 1380, "MYR": 4.4, "THB": 35, "IDR": 15900, "PHP": 57,
                "VND": 25200, "HKD": 7.8, "TWD": 32, "CNY": 7.2, "INR": 84, "LKR": 300, "AED": 3.67, "QAR": 3.64,
                "TRY": 34, "GBP": 0.79, "EUR": 0.93, "CHF": 0.88, "AUD": 1.52, "NZD": 1.66, "CAD": 1.38}
AIRLINES = ["SQ", "TR", "NH", "JL", "KE", "OZ", "CX", "TG", "MH", "AK", "VN", "3K", "7C", "BR"]


def h(*parts):
    """Stable number in [0, 1) from the inputs, so sample data is the same on every run."""
    digest = hashlib.sha256("|".join(str(p) for p in parts).encode()).hexdigest()
    return int(digest[:8], 16) / 0xFFFFFFFF


def sample_leg_usd(leg):
    return 90 + h("base", leg["from"], leg["to"]) * 420 + h("date", leg["date"]) * 60


CABIN_CLASS = {"economy": 1, "premium_economy": 2, "business": 3}      # Google Flights travel_class
SAMPLE_CABIN_FACTOR = {"economy": 1.0, "premium_economy": 1.7, "business": 3.4}


def sample(mode, legs, gl, currency, adults, cabin="economy", max_stops=None):
    rate = SAMPLE_RATES.get(currency, 1) * SAMPLE_CABIN_FACTOR.get(cabin, 1.0)
    market = 0.88 + h("market", gl, legs[0]["from"], legs[-1]["to"]) * 0.2
    options = []
    for i in range(4):
        if mode == "multicity":
            usd = sum(sample_leg_usd(l) for l in legs) * (1.05 + h("mc", gl, len(legs), legs[0]["date"]) * 0.5)
        else:
            usd = sample_leg_usd(legs[0])
        usd *= market * (1 + i * (0.06 + h("step", i, legs[0]["from"]) * 0.08)) * adults
        stops = 0 if max_stops == 0 or h("stops", i, legs[0]["to"], gl) > 0.45 else 1
        dep_hour = 6 + int(h("dep", i, legs[0]["date"], legs[0]["to"]) * 15)
        duration = 120 + int(h("dur", legs[0]["from"], legs[0]["to"]) * 420) + stops * 150
        arr = dep_hour * 60 + duration
        price = usd * rate
        options.append({
            "price": round(price, 0 if rate > 20 else 2), "currency": currency,
            "airlines": AIRLINES[int(h("al", i, legs[0]["from"], legs[0]["to"]) * len(AIRLINES))],
            "depart": "%s %02d:%02d" % (legs[0]["date"], dep_hour, 5 * int(h("min", i) * 11)),
            "arrive": "%02d:%02d%s" % ((arr // 60) % 24, arr % 60, " +1" if arr >= 1440 else ""),
            "duration_min": duration, "stops": stops})
    return options


def live(mode, legs, gl, currency, adults, cabin="economy", max_stops=None):
    params = {"engine": "google_flights", "hl": "en", "gl": gl, "currency": currency, "adults": adults,
              "travel_class": CABIN_CLASS.get(cabin, 1), "api_key": os.environ["SERPAPI_KEY"]}
    if max_stops is not None:
        params["stops"] = max_stops + 1  # 1 = nonstop only, 2 = one stop or fewer, 3 = two stops or fewer
    if mode == "multicity":
        params["type"] = "3"
        params["multi_city_json"] = json.dumps(
            [{"departure_id": l["from"], "arrival_id": l["to"], "date": l["date"]} for l in legs])
    else:
        params.update({"type": "2", "departure_id": legs[0]["from"], "arrival_id": legs[0]["to"],
                       "outbound_date": legs[0]["date"]})
    url = "https://serpapi.com/search.json?" + urllib.parse.urlencode(params)
    with urllib.request.urlopen(url, timeout=45) as resp:
        return parse(json.load(resp), currency, max_stops)


def parse(data, currency, max_stops=None):
    """Turns a raw SerpApi Google Flights response into the option list."""
    if data.get("error"):
        raise RuntimeError(data["error"])
    options = []
    for item in (data.get("best_flights") or []) + (data.get("other_flights") or []):
        segments = item.get("flights") or []
        if not segments or item.get("price") is None:
            continue
        options.append({
            "price": item["price"], "currency": currency,
            "airlines": "+".join(dict.fromkeys(s.get("airline", "?") for s in segments)),
            "depart": segments[0].get("departure_airport", {}).get("time", ""),
            "arrive": segments[-1].get("arrival_airport", {}).get("time", ""),
            "duration_min": item.get("total_duration", 0), "stops": len(segments) - 1})
    if max_stops is not None:  # the API was asked for this limit already; this keeps a stray result out
        options = [o for o in options if o["stops"] <= max_stops]
    options.sort(key=lambda o: o["price"])
    return options[:6]


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--mode", choices=["oneway", "multicity"], required=True)
    p.add_argument("--legs", required=True, help='JSON list of {"from","to","date"}')
    p.add_argument("--gl", required=True)
    p.add_argument("--currency", required=True)
    p.add_argument("--adults", type=int, default=1)
    p.add_argument("--cabin", choices=sorted(CABIN_CLASS), default="economy")
    p.add_argument("--max-stops", type=int, choices=[0, 1, 2], default=None, help="0 = direct only; omit for any")
    p.add_argument("--sample", action="store_true")
    p.add_argument("--response-file", help="raw SerpApi response fetched by the app; parse it instead of calling the API")
    a = p.parse_args()
    legs = json.loads(a.legs)
    try:
        if a.sample:
            out = {"source": "sample", "options": sample(a.mode, legs, a.gl, a.currency, a.adults, a.cabin, a.max_stops),
                   "error": None}
        elif a.response_file:
            with open(a.response_file, encoding="utf-8") as f:
                out = {"source": "serpapi", "options": parse(json.load(f), a.currency, a.max_stops), "error": None}
        else:
            out = {"source": "serpapi", "options": live(a.mode, legs, a.gl, a.currency, a.adults, a.cabin, a.max_stops),
                   "error": None}
    except Exception as e:  # report, never crash: the caller decides what to do
        out = {"source": "sample" if a.sample else "serpapi", "options": [], "error": "%s: %s" % (type(e).__name__, e)}
    json.dump(out, sys.stdout)


if __name__ == "__main__":
    main()
