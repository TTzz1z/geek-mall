# Open-loop benchmarks

Use disposable seeded stacks. The default output root is `D:\Temp\Codex\geekmall-upgrade-v2\perf`. An absolute `-OutDir` outside any Git worktree can override it. Set `PERF_USERNAME` and `PERF_PASSWORD` outside the command line. For search, set `PERF_ADMIN_USERNAME` and `PERF_ADMIN_PASSWORD`. The scripts require Python 3.10+ and k6.

## D2 paired checkout

Deploy both revisions with the observability and checkout overlays from this worktree. Use a separate Compose project and loopback ports for each deployment, and pass each project's Compose base first so app images build from that checkout. For a deployment in another checkout, set `OBS_FILES_ROOT` and `PERF_FILES_ROOT` to the absolute directories in this worktree so Compose mounts the same fixture and telemetry definitions. The checkout overlay accepts `PERF_MALL_WEB_PORT`, `PERF_ADMIN_WEB_PORT`, `PERF_MOBILE_UNIAPP_PORT`, `PERF_OPS_SCREEN_PORT` and `PERF_CHECKOUT_HELPER_PORT`. Assign a unique `PERF_AI_IMAGE` tag per deployment and use the observability port variables in [the stack guide](../observability/README.md). Keep the MySQL fixture, resource limits, and service configuration identical. Use an isolated shopper with an existing delivery address and a selected quantity-one cart item for SKU 11001. `PERF_ADDRESS_ID` and `PERF_SKU_ID` select a different checkout fixture. Ensure the test account access token lifetime covers each four-minute workload.

The candidate barrier proof runs one checkout at a time. Both scenarios hold Product's snapshot response until the runner samples the otherwise idle Trade pool. The benchmark then runs three baseline/candidate pairs for each mode, alternating which revision goes first. Each run warms for 60 seconds and measures 180 seconds with separate 12/s open-loop scenarios for CART and BUY_NOW. Both controls route through the fixture proxy. In 400 ms mode it adds 400 ms after receiving the real Product response, before returning it to Trade.

```powershell
pwsh -File scripts/perf-run.ps1 -DryRun
pwsh -File scripts/perf-run.ps1 -FixtureId demo-fixture-v1 `
  -BaselineRevision <baseline-sha> -CandidateRevision <candidate-sha> `
  -BaselineBase http://127.0.0.1:8088 -CandidateBase http://127.0.0.1:8188 `
  -BaselineHelper http://127.0.0.1:19005 -CandidateHelper http://127.0.0.1:19105 `
  -BaselinePrometheus http://127.0.0.1:9090 -CandidatePrometheus http://127.0.0.1:9190
```

The report includes each service revision, per-source offered and achieved load, drops, errors, successful preview latency percentiles, acquisition and usage histogram deltas, sampled Trade active/pending/max gauges, and RabbitMQ, MySQL and pool time series. Active connection-seconds use trapezoidal integration over the fixed measurement window and are divided by successful previews started in that window, including its drain. Acquisition p95 is interpolated from Hikari buckets. Compare stable business fingerprints per checkout source and review the barrier evidence with the paired performance checks. The D2 business regressions are exercised by the Trade worker and release gates.

## Order, search and deterministic AI

```powershell
pwsh -File scripts/perf-run.ps1 -Scenario OrderPayment -Base http://127.0.0.1:8088 -Prometheus http://127.0.0.1:9090
pwsh -File scripts/perf-run.ps1 -Scenario SearchReindex -Base http://127.0.0.1:8089 -Prometheus http://127.0.0.1:9090
pwsh -File scripts/perf-run.ps1 -Scenario AiSse -K6 <sse-enabled-k6-path> -Prometheus http://127.0.0.1:9090
```

Order/payment creates paid orders using `SIMULATED` and checks both persisted statuses. Seed enough stock for the configured load. Search runs public queries while an administrator rebuilds the index. Add `perf/compose.ai-sse.yml` for AI. It enables a local provider fixture with a fixed streaming response grounded in the demo catalog. The AI test checks that a tool ran and the fixture model completed the turn, and measures TTFT at the first non-empty `message.delta`. Build a compatible k6 with `xk6 build v1.1.0 --with github.com/phymbert/xk6-sse@v0.1.11`. When `-Prometheus` is set, AI writes its TTFT percentiles to the same local Prometheus remote-write receiver for Grafana.
