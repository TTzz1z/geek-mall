"""Sample Trade's Prometheus exposition every 100 ms and measure Hikari usage."""
import argparse
import bisect
import json
import math
import re
import threading
import time
from collections import defaultdict
from urllib.request import urlopen

INTERVAL = 0.1
PREFIX = "hikaricp_connections_"
LINE = re.compile(r'^(\w+)(?:\{([^}]*)\})?\s+(\S+)')
LABEL = re.compile(r'(\w+)="([^"]*)"')


def sample(url):
    started = time.time()
    with urlopen(url, timeout=0.5) as response:
        lines = response.read().decode().splitlines()
    values = defaultdict(dict)
    for line in lines:
        match = LINE.match(line)
        if not match or not match[1].startswith(PREFIX):
            continue
        metric = match[1][len(PREFIX):]
        labels = dict(LABEL.findall(match[2] or ""))
        value = float(match[3])
        if math.isfinite(value) and "pool" in labels:
            values[labels["pool"]][metric + ("|" + labels["le"] if "le" in labels else "")] = value
    if not values:
        raise ValueError("Trade scrape returned no Hikari pools")
    return {"time": (started + time.time()) / 2, "pools": dict(values)}


def collect(url, output, stop):
    deadline = time.monotonic()
    with output.open("w", encoding="utf-8") as file:
        while not stop.is_set():
            try:
                row = sample(url)
            except OSError:
                row = {"time": time.time(), "error": "scrape unavailable"}
            except ValueError:
                row = {"time": time.time(), "error": "invalid or missing Hikari metrics"}
            file.write(json.dumps(row) + "\n")
            file.flush()
            deadline += INTERVAL
            if deadline < time.monotonic():
                deadline += INTERVAL * math.ceil((time.monotonic() - deadline) / INTERVAL)
            stop.wait(max(0, deadline - time.monotonic()))


def delta_histogram(first, last, metric):
    prefix = metric + "_seconds_bucket|"
    before = {float(key.split("|")[1]): value for key, value in first.items() if key.startswith(prefix)}
    after = {float(key.split("|")[1]): value for key, value in last.items() if key.startswith(prefix)}
    if not before or before.keys() != after.keys() or math.inf not in after:
        raise ValueError(f"{metric} histogram unavailable or bucket boundaries changed")
    buckets = {bound: after[bound] - before[bound] for bound in sorted(after)}
    counts = list(buckets.values())
    if min(counts) < 0 or counts != sorted(counts):
        raise ValueError(f"{metric} histogram was reset")
    count = last[metric + "_seconds_count"] - first[metric + "_seconds_count"]
    seconds = last[metric + "_seconds_sum"] - first[metric + "_seconds_sum"]
    if count != buckets[math.inf] or seconds < 0:
        raise ValueError(f"{metric} histogram delta disagrees with the timer")
    return {"count": count, "sumSeconds": seconds,
            "cumulativeBuckets": [{"le": bound if math.isfinite(bound) else "+Inf", "count": value}
                                  for bound, value in buckets.items()]}


def p95_ms(histogram):
    target = histogram["count"] * 0.95
    if not target:
        return None
    lower, previous = 0, 0
    for bucket in histogram["cumulativeBuckets"]:
        bound, count = bucket["le"], bucket["count"]
        if bound == "+Inf":
            return None
        if count >= target:
            return 1000 * (lower + (bound - lower) * (target - previous) / (count - previous))
        lower, previous = bound, count
    return None


def summarize(path, start, end, successes):
    with path.open(encoding="utf-8") as file:
        samples = [json.loads(line) for line in file]
    times = [entry["time"] for entry in samples]
    left = bisect.bisect_right(times, start) - 1
    right = bisect.bisect_left(times, end)
    if left < 0 or right >= len(samples):
        raise ValueError("Gauge samples do not bracket the measurement window")
    window = [row for row in samples[left:right + 1] if "pools" in row]
    if not window or window[0]["time"] > start or window[-1]["time"] < end:
        raise ValueError("Successful gauge samples do not bracket the measurement window")
    gaps = [one["time"] - other["time"] for other, one in zip(window, window[1:])]
    if not gaps or max(gaps) > 0.35 or len(window) < (end - start) / INTERVAL * 0.95:
        raise ValueError("Insufficient 100 ms gauge sampling coverage")
    if any(len(row["pools"]) != 1 for row in window):
        raise ValueError("Expected exactly one Trade Hikari pool")
    pool_ids = {next(iter(row["pools"])) for row in window}
    if len(pool_ids) != 1:
        raise ValueError("The Trade Hikari pool changed")
    points = [next(iter(row["pools"].values())) for row in window]
    if any(point.get("max") != 8 for point in points):
        raise ValueError("Trade Hikari maximum must be eight throughout the measurement")
    if any(point.get("active", -1) < 0 or point.get("pending", -1) < 0 for point in points):
        raise ValueError("Trade Hikari active/pending gauge is missing")
    area = 0.0
    for before, after, a, b in zip(window, window[1:], points, points[1:]):
        t0, t1 = before["time"], after["time"]
        low, high = max(t0, start), min(t1, end)
        if high > low:
            active_at_midpoint = a["active"] + (b["active"] - a["active"]) * ((low + high) / 2 - t0) / (t1 - t0)
            area += active_at_midpoint * (high - low)
    first, last = points[0], points[-1]
    acquires = delta_histogram(first, last, "acquire")
    usage = delta_histogram(first, last, "usage")
    timeouts = last["timeout_total"] - first["timeout_total"]
    if timeouts < 0:
        raise ValueError("Hikari timeout counter reset")
    return {
        "pool": next(iter(pool_ids)), "max": 8, "activePeak": max(p["active"] for p in points),
        "pendingPeak": max(p["pending"] for p in points), "poolTimeouts": timeouts,
        "gaugeSamples": len(window), "failedScrapes": right - left + 1 - len(window), "maxGapSeconds": max(gaps),
        "activeConnectionSeconds": area, "activeConnectionSecondsPerSuccess": area / successes if successes else None,
        "acquireHistogram": acquires, "usageHistogram": usage, "acquireP95Ms": p95_ms(acquires),
    }


if __name__ == "__main__":
    from pathlib import Path

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("url")
    parser.add_argument("output", type=Path)
    parser.add_argument("--seconds", type=float, default=10)
    args = parser.parse_args()
    stop = threading.Event()
    timer = threading.Timer(args.seconds, stop.set)
    timer.start()
    try:
        collect(args.url, args.output, stop)
    finally:
        timer.cancel()
