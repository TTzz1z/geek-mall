"""Verify telemetry surfaced by the local Grafana Tempo and Prometheus APIs."""
import argparse
import json
import re
import time
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request, urlopen
from uuid import uuid4

APPLICATIONS = {
    "gateway", "auth-system", "merchant-product", "inventory-fulfillment", "search-recommend",
    "trade", "member", "marketing", "aftersale", "service-center", "settlement", "ai",
}


def get_json(url, payload=None):
    body = json.dumps(payload).encode() if payload is not None else None
    request = Request(url, data=body, headers={"Accept": "application/json", "Content-Type": "application/json"})
    with urlopen(request, timeout=5) as response:
        return json.load(response)


def trace(tempo, trace_id):
    try:
        return get_json(f"{tempo}/api/traces/{trace_id}")
    except HTTPError as error:
        if error.code == 404:
            return {}
        raise


def attributes(item):
    return {pair["key"]: next(iter(pair["value"].values())) for pair in item.get("attributes", [])}


def spans(document):
    output = []
    for batch in document.get("batches", document.get("resourceSpans", [])):
        service = attributes(batch.get("resource", {})).get("service.name")
        for scope in batch.get("scopeSpans", batch.get("instrumentationLibrarySpans", [])):
            output.extend(dict(span, service=service) for span in scope["spans"])
    return output


def ancestors(child, by_id):
    parent = child.get("parentSpanId")
    seen = set()
    while parent in by_id and parent not in seen:
        seen.add(parent)
        span = by_id[parent]
        yield span
        parent = span.get("parentSpanId")


def assert_topology(mode, trace_documents):
    entries = [span for doc in trace_documents for span in spans(doc)]
    by_id = {span["spanId"]: span for span in entries}

    def test(span, service, name):
        return span.get("service") == service and span.get("name") == name

    def inherits(child, service, name):
        return any(test(parent, service, name) for parent in ancestors(child, by_id))

    if mode == "checkout":
        ok = any(test(span, "merchant-product", "HTTP server")
                 and inherits(span, "trade", "HTTP server")
                 and inherits(span, "gateway", "HTTP server") for span in entries)
    elif mode == "ai":
        ok = any(test(span, "ai", "ai.agent.tool")
                 and inherits(span, "ai", "ai.agent.turn")
                 and inherits(span, "ai", "HTTP server")
                 and inherits(span, "gateway", "HTTP server") for span in entries)
    else:
        producers = [span for span in entries if span["name"] == "RabbitMQ publish"]
        consumers = [span for span in entries if span["name"] == "RabbitMQ consume"]
        ok = any(any(parent["spanId"] == producer["spanId"] for parent in ancestors(child, by_id))
                 or any(link.get("spanId") == producer["spanId"] and link.get("traceId") == producer["traceId"]
                        for link in child.get("links", []))
                 for producer in producers for child in consumers)
    if not ok:
        raise ValueError(f"Missing linked {mode} spans; found {len(entries)} spans in supplied traces")
    return {"verified": mode, "spanCount": len(entries)}


def redaction_probe(collector):
    trace_id = uuid4().hex
    canaries = ["JWT-CANARY", "INTERNAL-KEY-CANARY", "WS-TICKET-CANARY", "PROMPT-CANARY"]

    def attr(key, value):
        return {"key": key, "value": {"stringValue": value}}

    now = time.time_ns()
    span = {"traceId": trace_id, "spanId": uuid4().hex[:16], "kind": 2,
            "name": "GET /ws/service/chat?ticket=" + canaries[2], "traceState": "vendor=" + canaries[0],
            "startTimeUnixNano": str(now - 10000000), "endTimeUnixNano": str(now),
            "attributes": [attr("http.request.header.authorization", canaries[0]),
                           attr("http.request.header.x-internal-key", canaries[1]),
                           attr("url.query", "ticket=" + canaries[2]), attr("gen_ai.prompt", canaries[3]),
                           attr("http.request.method", "GET")],
            "status": {"code": 2, "message": canaries[1]},
            "events": [{"name": canaries[3], "timeUnixNano": str(now - 1),
                        "attributes": [attr("exception.message", canaries[0])]}]}
    payload = {"resourceSpans": [{"resource": {"attributes": [attr("service.name", "redaction-probe"),
                attr("process.command_line", canaries[1])]}, "scopeSpans": [{"scope": {"name": canaries[3],
                "attributes": [attr("secret", canaries[3])]}, "spans": [span]}]}]}
    reply = get_json(collector + "/v1/traces", payload)
    if int(reply.get("partialSuccess", {}).get("rejectedSpans", 0)):
        raise ValueError("Collector rejected the redaction test span")
    return trace_id, canaries


def verify_redaction(document, canaries):
    result = spans(document)
    if len(result) != 1 or result[0]["name"] != "HTTP server":
        raise ValueError("Sanitized redaction probe did not reach Tempo")
    if attributes(result[0]) != {"http.request.method": "GET"}:
        raise ValueError("Sanitized redaction probe has unexpected span attributes")
    if any(canary in json.dumps(document) for canary in canaries):
        raise ValueError("Sensitive canary persisted in Tempo")
    return {"verified": "redaction", "spanCount": len(result)}


def verify_scrapes(prometheus):
    query = urlencode({"query": 'up{job="spring-actuator"}'})
    rows = get_json(prometheus + "/api/v1/query?" + query)["data"]["result"]
    healthy = {row["metric"]["service"] for row in rows if row["value"][1] == "1"}
    if healthy != APPLICATIONS or len(rows) != len(APPLICATIONS):
        raise ValueError("Missing, unhealthy or duplicate application scrapes: " +
                         ", ".join(sorted(APPLICATIONS - healthy)))
    return {"verified": "scrapes", "services": sorted(healthy)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("check", choices=("redaction", "checkout", "ai", "rabbit", "scrapes", "new-trace"))
    parser.add_argument("--trace", action="append", default=[], help="Tempo trace ID, repeat for linked RabbitMQ traces")
    parser.add_argument("--tempo", default="http://127.0.0.1:3200")
    parser.add_argument("--collector", default="http://127.0.0.1:4318")
    parser.add_argument("--prometheus", default="http://127.0.0.1:9090")
    parser.add_argument("--wait", type=float, default=30)
    args = parser.parse_args()
    if args.check == "new-trace":
        identifier = uuid4().hex
        print(json.dumps({"traceId": identifier, "traceparent": "00-" + identifier + "-" + uuid4().hex[:16] + "-01"}))
        return
    if args.check == "scrapes":
        print(json.dumps(verify_scrapes(args.prometheus)))
        return
    if args.check == "redaction":
        trace_id, canaries = redaction_probe(args.collector)
        identifiers = [trace_id]
    else:
        identifiers = args.trace
        if not identifiers or any(not re.fullmatch(r"[0-9a-fA-F]{32}", value) for value in identifiers):
            parser.error("Pass a 32-digit hexadecimal trace ID with --trace")
    deadline = time.monotonic() + args.wait
    while True:
        documents = [trace(args.tempo, identifier) for identifier in identifiers]
        try:
            result = (verify_redaction(documents[0], canaries) if args.check == "redaction"
                      else assert_topology(args.check, documents))
        except ValueError as error:
            if time.monotonic() >= deadline:
                parser.exit(1, f"{error}\n")
            time.sleep(1)
        else:
            print(json.dumps({**result, "traceIds": identifiers}))
            return


if __name__ == "__main__":
    main()
