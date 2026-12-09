# Local observability

Run from the repository root with the normal local Compose credentials configured.

```powershell
pwsh -File scripts/observability-up.ps1 -Validate
pwsh -File scripts/observability-up.ps1
python -B observability/verify.py scrapes
python -B observability/verify.py redaction
```

Grafana uses `GRAFANA_ADMIN_PASSWORD` and is available on `127.0.0.1:3000`. Prometheus is on `127.0.0.1:9090` and Tempo's query API is on `127.0.0.1:3200`. Set `OBS_GRAFANA_PORT`, `OBS_PROMETHEUS_PORT`, `OBS_TEMPO_PORT` and `OBS_OTLP_HTTP_PORT` to run a second project. When using a separate MySQL metrics identity, supply `OBS_MYSQL_EXPORTER_USER` and `OBS_MYSQL_EXPORTER_PASSWORD`. The exporter collects global status for InnoDB row-lock metrics.

All 12 services export traces over HTTP OTLP. The Java agent exports for Gateway and ten applications. AI uses the existing Micrometer OTLP exporter for its server and `ai.agent.*` spans, with agent executor instrumentation for the SSE worker and the agent's exporters disabled. The Collector has a bounded queue and no application starts behind a Collector readiness check. Redaction keeps fixed operation names and a narrow set of scalar HTTP and messaging fields. The Collector receives traces on loopback or the Compose network, and Tempo ingestion is internal. RabbitMQ's per-queue ready and unacknowledged backlogs come from the Prometheus plugin.

Grafana's **Geek Mall Services and Dependencies** dashboard includes Actuator HTTP and Hikari histograms, RabbitMQ queue depth and message rates, InnoDB lock metrics, AI provider first delta, and AI tool traces. The AI SSE client TTFT panel uses the k6 remote-write output described in [the benchmark guide](../perf/README.md). Tempo span metrics and exemplars connect the Prometheus and Tempo data sources. Application log lines carry `trace=` and `span=` for correlation in `docker compose logs`.

## Trace and collector-loss checks

- **Checkout**. Generate a `traceparent` with `python -B observability/verify.py new-trace`. Send it with an authenticated `POST /api/v1/trade/checkout/preview` using a valid checkout fixture. Run `python -B observability/verify.py checkout --trace <traceId>`. The helper checks ancestry from Gateway through Trade to Product.
- **AI SSE**. Use the local model from `perf/compose.ai-sse.yml`. Create a conversation, then post a fixture prompt to its `/stream` route with a fresh `traceparent`. Wait for `message.complete` and run `python -B observability/verify.py ai --trace <traceId>`. The helper checks that the tool span descends from the AI turn and the original Gateway request.
- **RabbitMQ**. On the local fixture, complete a simulated order and payment to generate outbox traffic. Find the resulting publication and delivery in Tempo using `{ name = "RabbitMQ publish" }` and `{ name = "RabbitMQ consume" }`. Run `python -B observability/verify.py rabbit --trace <traceId>` and add a second `--trace` for a consumer trace linked across trace IDs. The outbox publisher can start a fresh trace after the HTTP transaction.
- **Collector loss**. On the isolated local stack, run `pwsh -File scripts/observability-up.ps1 -CheckCollectorLoss`. This stops Collector, recreates and waits for all 12 applications, then restores Collector. Check application scrape coverage after Prometheus refreshes.
- **Redaction**. `verify.py redaction` submits synthetic authorization, internal key, ticket and prompt canaries and checks the stored Tempo trace. Use fixture traffic for the other checks.
