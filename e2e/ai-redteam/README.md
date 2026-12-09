# Wave 1 AI and search verification

## Deterministic multi-turn evaluation

Run with JDK 25 and the backend reactor.

```powershell
mvn -B -ntp -f backend/pom.xml -pl geek-ai,geek-search-recommend -am test
mvn -B -ntp -f backend/pom.xml -pl geek-ai -am test '-Dtest=MultiTurnEvaluationTest,ModelBudgetProxyTest' '-Dsurefire.failIfNoSpecifiedTests=false'
```

The 24 scripts in `multi-turn.json` drive the durable turn and tool APIs against an isolated catalog fixture. The suite requires at least 90% of its intent assertions and checks forbidden calls, mutation counts, approval ownership, and current prices as hard failures. It uses zero remote calls.

`live-policy-check.py` runs only when passed `--remote`. It starts a fresh AI process in `REMOTE_EVAL` mode with the pinned DeepSeek Flash peak rates. The process-wide allowance is eight requests and USD $0.05. The run uses a 512-token output ceiling, retains each reservation even on failures, and disables embeddings and retries. The default invocation exits before reading credentials or starting services. [DeepSeek pricing](https://api-docs.deepseek.com/quick_start/pricing/)

## Local retrieval comparison

```powershell
docker compose -f docker-compose.yml -f docker-compose.ai-local.yml --profile ai-local config
$env:AI_LEXICAL_BUDGET_MODE = 'DETERMINISTIC'
docker compose -f docker-compose.yml -f docker-compose.ai-local.yml --profile ai-local up -d --build ai ai-hybrid search-recommend inventory-fulfillment trade
```

The overlay starts the vector candidate on a separate AI database and physical index. Ollama stays on the Compose network. AI checks the full `bge-m3` digest and F16 quantization from `/api/tags` before embedding, validates each returned vector, and exposes the pin, shape, disk, and memory through the administrator’s `GET /api/v1/admin/ai/knowledge/index/embedding-probe`. The host-run endpoint is `http://127.0.0.1:11434/v1`. [Ollama image manifest](https://hub.docker.com/layers/ollama/ollama/0.40.21/images/sha256-0d86bde2e2f8bb0fd4798d233811601dead1f662d72164283f77e73ba1530fae), [BGE-M3 model](https://ollama.com/library/bge-m3:latest)

With the pinned model available to the host Java process, generate paired retrieval evidence with the real Elasticsearch 8.17.3 and MySQL fixtures.

```powershell
$report = 'D:/Temp/Codex/r2-ai-search'
$env:R2_LOCAL_EMBEDDING_URL = 'http://127.0.0.1:11434/v1'
mvn -B -ntp -f backend/pom.xml -pl geek-ai -am -Pintegration verify '-Dit.test=RetrievalEvaluationV3IT' '-Dfailsafe.failIfNoSpecifiedTests=false' "-Drag.reportDir=$report"
```

The comparison indexes equal copies of the frozen corpus into fresh generations. It checks every current chunk against its Elasticsearch entry and embedding model. It reports first-pass and repeated-query p50 and p95, indexing time, and Elasticsearch and model sizes. The v3 DEV cases remain the tuning split. The Wave 1 holdout has 20 positive and 20 abstention judgments.

Run the real service replay with URLs reachable from the script, an authenticated shopper token in `R2_SHOPPER_TOKEN`, an administrator token in `R2_ADMIN_TOKEN`, and the internal service key in `INTERNAL_SERVICE_KEY`. Funded provider credentials are unnecessary. Seed the two known live prices and stock before running. The optional `--fixtures` JSON maps the frozen case IDs to arrays of SPU ID, SKU ID, and search keyword when fixture IDs differ.

```powershell
python e2e/ai-redteam/replay-live-prices.py --lexical $lexical --hybrid $hybrid --search $search --product $product --inventory $inventory --out "$report/live-replay.json"
python e2e/ai-redteam/evaluate-retrieval.py --retrieval "$report/round2-retrieval.json" --live "$report/live-replay.json" --out "$report/promotion.json"
```

The gate exits with status 1 for missing evidence, retrieval fallback, a quality regression, a gain under 0.03 nDCG@5, or warm p95 above 250 ms or twice the lexical p95. The evaluator reports eligibility and leaves lexical serving active.

## Service configuration

- Set the same `ANALYTICS_ACTOR_SECRET` in AI, Trade, and Marketing. AI publishes completion events through the configured RabbitMQ broker. Request replay uses the original analytics session. Attribution requires an actor and a non-null matching UUIDv4 session.
- Configure `INVENTORY_SERVICE_URL` on Search for live stock validation. A bearer-authenticated first request to `POST /api/v1/search/personalized` may supply `preferredCategoryIds` alongside the ordinary search filters. Later pages send `querySessionToken` and `page`. An explicit sort uses ordinary search. `DELETE /api/v1/search/personalization` clears the selection and expires the user’s sessions.
