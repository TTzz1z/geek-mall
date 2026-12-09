"""Run the frozen checkout pairs or a representative open-loop scenario."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import json
from pathlib import Path
import os
import shutil
import subprocess
import threading
import time
from urllib.parse import urlencode, urlparse
from urllib.request import Request, urlopen

from hikari_sampler import collect, sample, summarize

ROOT = Path(__file__).resolve().parent
SOURCES = {"CART": "cart", "BUY_NOW": "buy_now"}
OFFERED_PER_SOURCE = 12 * 180
OPERATIONS = {
    "rabbitReady": "rabbitmq_detailed_queue_messages_ready",
    "rabbitUnacked": "rabbitmq_detailed_queue_messages_unacked",
    "rabbitPublishedPerSecond": "sum(rate(rabbitmq_detailed_exchange_messages_published_total[1m]))",
    "rabbitDeliveredPerSecond": "sum(rate(rabbitmq_detailed_queue_messages_delivered_ack_total[1m]))",
    "mysqlCurrentRowLockWaits": "mysql_global_status_innodb_row_lock_current_waits",
    "mysqlRowLockWaits": "mysql_global_status_innodb_row_lock_waits",
    "mysqlRowLockTimeMs": "mysql_global_status_innodb_row_lock_time",
    "tradePoolActive": 'hikaricp_connections_active{service="trade"}',
    "tradePoolPending": 'hikaricp_connections_pending{service="trade"}',
    "tradePoolMax": 'hikaricp_connections_max{service="trade"}',
}


def http_json(url, body=None):
    data = json.dumps(body).encode() if body is not None else None
    with urlopen(Request(url, data=data, headers={"Content-Type": "application/json"}), timeout=20) as response:
        return json.load(response)


def endpoint(value):
    parsed = urlparse(value)
    if parsed.scheme not in ("http", "https") or not parsed.hostname or parsed.username or parsed.query or parsed.fragment:
        raise argparse.ArgumentTypeError("expected an HTTP URL without credentials, query or fragment")
    return value.rstrip("/")


def external_directory(path):
    path = path.resolve()
    if path.is_relative_to(ROOT.parent) or any((item / ".git").exists() for item in (path, *path.parents)):
        raise ValueError("Report output must be outside every Git working tree")
    return path


def percentile(numbers, p):
    if not numbers:
        return None
    index = (len(numbers) - 1) * p
    lower = int(index)
    ordered = sorted(numbers)
    return ordered[lower] + (ordered[min(lower + 1, len(numbers) - 1)] - ordered[lower]) * (index - lower)


def checkout_metrics(points):
    windows, starts, drops, latencies, results = {}, Counter(), [], [], []
    with points.open(encoding="utf-8") as file:
        for line in file:
            row = json.loads(line)
            if row.get("type") != "Point":
                continue
            metric, data = row["metric"], row["data"]
            tags = data.get("tags") or {}
            if metric == "checkout_started":
                windows[tags["source"]] = int(tags["measurement_start"]) / 1000
                starts[tags["source"]] += int(data["value"])
            elif metric == "dropped_iterations":
                timestamp = datetime.fromisoformat(data["time"].replace("Z", "+00:00")).timestamp()
                drops.append((timestamp, tags.get("scenario"), int(data["value"])))
            elif metric == "checkout_result":
                results.append(tags)
            elif metric == "checkout_latency":
                latencies.append((tags, data["value"]))
    if set(windows) != set(SOURCES) or max(windows.values()) - min(windows.values()) > 0.1:
        raise ValueError("Checkout measurement windows unavailable or out of sync")
    per_source = {}
    for source, scenario in SOURCES.items():
        rows = [row for row in results if row["source"] == source]
        successes = sum(row["success"] == "true" for row in rows)
        dropped = sum(value for t, s, value in drops if s == scenario and windows[source] <= t < windows[source] + 180)
        if abs(starts[source] + dropped - OFFERED_PER_SOURCE) > 2:
            raise ValueError(f"Incomplete k6 scheduler accounting for {source}")
        successful_latencies = [value for tags, value in latencies
                                if tags["source"] == source and tags["success"] == "true"]
        if successes != len(successful_latencies):
            raise ValueError(f"Latency and completion counts differ for {source}")
        per_source[source] = {
            "offered": OFFERED_PER_SOURCE, "started": starts[source], "successes": successes,
            "offeredPerSecond": 12, "achievedPerSecond": successes / 180,
            "latencyMs": {f"p{p}": percentile(successful_latencies, p / 100) for p in (50, 95, 99)},
            "completed": len(rows), "drops": dropped, "unfinished": starts[source] - len(rows),
            "errors": len(rows) - successes, "outcomes": dict(Counter(row["result"] for row in rows)),
            "businessFingerprints": dict(Counter(row["fingerprint"] for row in rows if row.get("fingerprint"))),
        }
    start = min(windows.values())
    success_latencies = [value for tags, value in latencies if tags["success"] == "true"]
    return start, start + 180, {
        "offeredPerSecond": 24, "achievedPerSecond": len(success_latencies) / 180,
        "successes": len(success_latencies), "errors": sum(row["errors"] for row in per_source.values()),
        "drops": sum(row["drops"] for row in per_source.values()),
        "latencyMs": {f"p{p}": percentile(success_latencies, p / 100) for p in (50, 95, 99)},
        "perSource": per_source,
    }


def operation_metrics(prometheus, start, end):
    rows = {}
    for name, query in OPERATIONS.items():
        args = urlencode({"query": query, "start": start, "end": end, "step": 5})
        response = http_json(prometheus + "/api/v1/query_range?" + args)
        if response.get("status") != "success":
            raise ValueError(f"Prometheus query failed for {name}")
        rows[name] = response["data"]["result"]
    return rows


def probe_barrier(base, helper):
    def app(route, payload=None, token=None):
        headers = {"Content-Type": "application/json", "X-Client-Type": "WEB"}
        if token:
            headers["Authorization"] = "Bearer " + token
        body = json.dumps(payload).encode() if payload is not None else None
        with urlopen(Request(base + route, data=body, headers=headers), timeout=18) as reply:
            response = json.load(reply)
        if str(response.get("code")) != "0":
            raise ValueError("Checkout barrier fixture API failed")
        return response["data"]

    token = app("/api/v1/auth/login/password", {"username": os.environ["PERF_USERNAME"],
                "password": os.environ["PERF_PASSWORD"]})["accessToken"]
    addresses = app("/api/v1/user/addresses", token=token)
    desired = os.getenv("PERF_ADDRESS_ID")
    address = next((row["id"] for row in addresses if not desired or str(row["id"]) == desired), None)
    if address is None:
        raise ValueError("Seed a benchmark delivery address before running")
    sku = os.getenv("PERF_SKU_ID", "11001")
    cart = app("/api/v1/trade/cart", token=token)["shops"]
    item = next((row for shop in cart for row in shop["items"] if str(row["skuId"]) == sku
                 and row["quantity"] == 1 and row["selected"]), None)
    if item is None:
        raise ValueError("Seed a selected quantity-1 benchmark cart item")
    rows = {}
    for source, selection in (("CART", {"cartItemIds": [item["id"]]}),
                              ("BUY_NOW", {"directItem": {"skuId": sku, "quantity": 1}})):
        empty = next(iter(sample(helper + "/metrics")["pools"].values()))
        if empty["active"] != 0 or empty["pending"] != 0:
            raise ValueError("Run the barrier proof on an idle candidate Trade instance")
        http_json(helper + "/config", {"delayMs": 0, "barrier": True})
        with ThreadPoolExecutor(max_workers=1) as executor:
            pending = executor.submit(app, "/api/v1/trade/checkout/preview",
                                      {"source": source, "addressId": address, "deliveryMethod": "EXPRESS", **selection}, token)
            try:
                stop_at = time.monotonic() + 8
                while not http_json(helper + "/state")["barrierWaiting"]:
                    if pending.done() or time.monotonic() >= stop_at:
                        raise ValueError(f"{source} preview did not reach the snapshot response barrier")
                    time.sleep(0.05)
                live = [next(iter(sample(helper + "/metrics")["pools"].values()))["active"] for _ in range(3)]
            finally:
                http_json(helper + "/release", {})
            rows[source] = {"activeWhileHeld": live, "checkoutCompleted": bool(pending.result().get("checkoutToken"))}
    return rows


def run_k6(args, base, script, directory, points=None):
    summary = directory / (script + "-summary.json")
    command = [args.k6, "run", "--quiet", "--summary-export", str(summary)]
    if points:
        command += ["--out", "json=" + str(points)]
    env = dict(os.environ, PERF_BASE=base)
    if script == "ai-sse" and args.prometheus:
        command += ["--out", "experimental-prometheus-rw", "--tag", "run_id=" + directory.name]
        env.update(K6_PROMETHEUS_RW_SERVER_URL=args.prometheus + "/api/v1/write",
                   K6_PROMETHEUS_RW_TREND_STATS="p(50),p(95),p(99)")
    command.append(str(ROOT / "k6" / (script + ".js")))
    for key in ("K6_HTTP_DEBUG", "K6_OUT"):
        env.pop(key, None)
    with (directory / "k6.log").open("w", encoding="utf-8") as log:
        return subprocess.run(command, env=env, stdout=log, stderr=subprocess.STDOUT, timeout=420).returncode


def checkout_run(args, target, delay, directory):
    base, helper, prometheus = target
    directory.mkdir()
    points = directory / "k6-points.jsonl"
    gauges = directory / "hikari-100ms.jsonl"
    result = {"base": base, "delayMs": delay}
    try:
        setting = http_json(helper + "/config", {"delayMs": delay})
        if setting["delayMs"] != delay or setting["barrierArmed"]:
            raise ValueError("Snapshot delay fixture did not accept the requested mode")
        if [pool.get("max") for pool in sample(helper + "/metrics")["pools"].values()] != [8]:
            raise ValueError("Benchmark needs exactly one Trade Hikari pool of eight")
        stop = threading.Event()
        thread = threading.Thread(target=collect, args=(helper + "/metrics", gauges, stop), daemon=True)
        thread.start()
        try:
            result["k6ExitCode"] = run_k6(args, base, "checkout", directory, points)
            # Capture a gauge after the measurement window even when the executor exits immediately.
            time.sleep(0.22)
        finally:
            stop.set()
            thread.join()
        start, end, result["checkout"] = checkout_metrics(points)
        result["measurementWindowUtc"] = [datetime.fromtimestamp(t, timezone.utc).isoformat() for t in (start, end)]
        result["hikari"] = summarize(gauges, start, end, result["checkout"]["successes"])
        result["brokerAndDatabase"] = operation_metrics(prometheus, start, end)
        result["snapshotRequests"] = http_json(helper + "/state")["snapshotRequests"]
        if result["snapshotRequests"] < result["checkout"]["successes"]:
            raise ValueError("Snapshot delay fixture did not see every successful preview")
    except (ValueError, OSError, KeyError, subprocess.SubprocessError) as error:
        result["error"] = str(error)
    finally:
        try:
            http_json(helper + "/config", {"delayMs": 0})
        except (OSError, ValueError) as error:
            result["delayResetError"] = type(error).__name__
    return result


def compare(baseline, candidate, delay):
    if any(row.get("k6ExitCode") != 0 or "error" in row or "delayResetError" in row for row in (baseline, candidate)):
        return {"pass": False, "checks": {"runCompleted": False}}
    b, c = baseline["hikari"], candidate["hikari"]
    old, new = baseline["checkout"]["perSource"], candidate["checkout"]["perSource"]
    b_area, c_area = b["activeConnectionSecondsPerSuccess"], c["activeConnectionSecondsPerSuccess"]
    b_wait, c_wait = b["acquireP95Ms"], c["acquireP95Ms"]
    checks = {
        "businessParity": all(len(old[s]["businessFingerprints"]) == 1 and
                              old[s]["businessFingerprints"].keys() == new[s]["businessFingerprints"].keys()
                              for s in SOURCES),
        "poolAndBrokerMetricsPresent": all(all(row["brokerAndDatabase"].values()) for row in (baseline, candidate)),
        "candidateAchieves99Percent": candidate["checkout"]["successes"] >= 0.99 * OFFERED_PER_SOURCE * 2,
        "candidateNoPoolTimeouts": c["poolTimeouts"] == 0,
        "candidateAcquireP95AtMost10Ms": c_wait is not None and c_wait <= 10,
    }
    if delay:
        checks["atLeast50PercentFewerConnectionSecondsPerSuccess"] = bool(b_area and c_area is not None and c_area <= 0.5 * b_area)
        checks["atLeast50PercentLowerAcquireP95WhenBaselineExceeds10Ms"] = (
            b_wait is not None and c_wait is not None and (b_wait <= 10 or c_wait <= b_wait * 0.5))
    return {"pass": all(checks.values()), "checks": checks,
            "connectionSecondsReductionFraction": 1 - c_area / b_area if b_area and c_area is not None else None,
            "acquireP95ReductionFraction": 1 - c_wait / b_wait if b_wait and c_wait is not None else None}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scenario", choices=("checkout", "order-payment", "search-reindex", "ai-sse"), default="checkout")
    parser.add_argument("--base", type=endpoint, default="http://127.0.0.1:8088")
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--k6", default="k6")
    parser.add_argument("--prometheus", type=endpoint, help="Scrape source for representative workloads")
    parser.add_argument("--fixture-id")
    for side in ("baseline", "candidate"):
        for suffix in ("base", "helper", "prometheus"):
            parser.add_argument(f"--{side}-{suffix}", type=endpoint)
        parser.add_argument(f"--{side}-revision")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    try:
        directory = external_directory(args.out_dir)
    except ValueError as error:
        parser.error(str(error))
    plan = {"scenario": args.scenario, "outputRoot": str(directory)}
    if args.scenario != "checkout":
        plan.update({"base": args.base, "prometheus": args.prometheus})
    if args.scenario == "checkout":
        baseline = (args.baseline_base, args.baseline_helper, args.baseline_prometheus)
        candidate = (args.candidate_base, args.candidate_helper, args.candidate_prometheus)
        plan.update({"baseline": baseline, "candidate": candidate, "trialsPerMode": 3, "delaysMs": [0, 400],
                     "warmupSeconds": 60, "measurementSeconds": 180, "offeredPerSecond": 24,
                     "tradePoolSize": 8, "gaugeSampleIntervalMs": 100})
    if args.dry_run:
        print(json.dumps(plan, indent=2))
        return 0
    if not shutil.which(args.k6):
        parser.error("k6 executable missing. The AI scenario requires a k6 binary with k6/x/sse.")
    if args.scenario == "checkout":
        if not all((*baseline, *candidate, args.fixture_id, args.baseline_revision, args.candidate_revision)):
            parser.error("checkout requires each side's base, delay helper, Prometheus URL and revision, plus a shared fixture ID")
        if any(a == b for a, b in zip(baseline, candidate)):
            parser.error("use separate endpoints for the baseline and candidate deployments")
    user_prefix = "PERF_ADMIN_" if args.scenario == "search-reindex" else "PERF_"
    if any(not os.getenv(user_prefix + suffix) for suffix in ("USERNAME", "PASSWORD")):
        parser.error("set the benchmark fixture username and password environment variables")

    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S-%fZ")
    output = directory / (args.scenario + "-" + stamp)
    output.mkdir(parents=True)
    k6_version = subprocess.run([args.k6, "version"], check=True, capture_output=True, text=True).stdout.strip()
    report = {**plan, "runId": stamp, "k6Version": k6_version, "fixtureId": args.fixture_id}
    file = output / "report.json"

    def save_report():
        staged = file.with_suffix(".tmp")
        staged.write_text(json.dumps(report, indent=2, allow_nan=False) + "\n", encoding="utf-8")
        staged.replace(file)

    if args.scenario == "checkout":
        report.update({"baselineRevision": args.baseline_revision, "candidateRevision": args.candidate_revision, "pairs": []})
        try:
            report["candidateBarrier"] = probe_barrier(candidate[0], candidate[1])
            report["candidateBarrierPass"] = all(row["activeWhileHeld"] == [0, 0, 0] and row["checkoutCompleted"]
                                                 for row in report["candidateBarrier"].values())
        except (OSError, ValueError, KeyError) as error:
            report["candidateBarrierError"] = str(error)
            report["candidateBarrierPass"] = False
        for trial in range(1, 4):
            for delay in (0, 400):
                runs = {}
                order = (("baseline", baseline), ("candidate", candidate))
                if (trial + (delay != 0)) % 2 == 0:
                    order = order[::-1]
                for name, target in order:
                    print(f"Pair {trial}, {delay} ms, {name}", flush=True)
                    runs[name] = checkout_run(args, target, delay, output / f"{trial}-{delay}-{name}")
                report["pairs"].append({"trial": trial, "delayMs": delay, **runs,
                                        "acceptance": compare(runs["baseline"], runs["candidate"], delay)})
                save_report()
        report["pass"] = report["candidateBarrierPass"] and all(pair["acceptance"]["pass"] for pair in report["pairs"])
    else:
        start = time.time()
        try:
            report["k6ExitCode"] = run_k6(args, args.base, args.scenario, output)
            summary = output / (args.scenario + "-summary.json")
            if summary.exists():
                report["k6Summary"] = json.loads(summary.read_text(encoding="utf-8"))["metrics"]
            if args.prometheus:
                report["brokerDatabaseAndPool"] = operation_metrics(args.prometheus, start, time.time())
            report["pass"] = report["k6ExitCode"] == 0
        except (ValueError, OSError, KeyError, subprocess.SubprocessError) as error:
            report.update({"error": str(error), "pass": False})
    save_report()
    print(f"REPORT {file}")
    return 0 if report["pass"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
