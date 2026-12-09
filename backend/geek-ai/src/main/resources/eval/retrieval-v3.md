# 检索与问答质量评测 v3（Batch 09）

> 历史基线 [`retrieval-v2.md`](./retrieval-v2.md) 与原始 62 题数据集 [`retrieval-v2.json`](./retrieval-v2.json) 完整保留不变，用于可比回归。

## 1. 评测目标与边界说明

1. **严格区分离线/本地与远程付费 LLM 证据**：
   - 本次评测在无付费外部 LLM 配额消耗、本地主机未运行 Ollama（`http://127.0.0.1:11434` / `11435` 未启动且 `D:\OllamaModels\blobs` 为空）的环境下执行。
   - **实际远程付费 LLM 调用次数 = `0`（真实外部账单 `$0.00`）**；`ai_model_call_log` 中的 `perCallEstimatedCostUsd`（约 `$0.000435`/次）为本地降级/草稿估算记账值，不代表真实付费模型消耗。
   - 评测后端使用真实 Testcontainers **MySQL 8.4** 与 **Elasticsearch 8.17.3**，召回引擎为 **BM25 (`LEXICAL`) + 字段级证据门禁 (`FieldEvidenceGrounder`)**，端到端问答经由 `OrchestratorService` → `PlanValidator` → `ToolExecutor` → `HybridRagService` → `AnswerGrounding` 执行，实时商品报价通过隔离的实时 SKU 业务接口夹具验证。
   - 若生产部署启用真实 1024 维 embedding 服务（如 `BAAI/bge-m3` / `bge-m3:latest`），`HybridRagService` 将同时叠加 `KNOWLEDGE_MINIMUM_SIMILARITY=0.62` 语义门禁与 `FieldEvidenceGrounder` 字段级证据门禁；更换 embedding 模型或语料时须在 DEV 集重新校准。

2. **核心机制升级（Batch 09）**：
   - **字段级证据门禁与实体消歧 (`FieldEvidenceGrounder`)**：区分「文档提到商品型号/大类」与「文档明确给出所问字段/条款值」。支持型号/近邻型号消歧（如 `Air 14` vs `Pro 16`、`NovaBuds Pro` vs `NovaBuds Lite`）、字段级显式证据匹配（显存 VRAM、显卡、内存扩展、刷新率/色域/亮度拆分、防水等级、BIOS 密码、客服热线、退款到账时限 SLA、退货运费、发票税率、优惠叠加、海外关税、无线充电等）以及同文档多切片联合支撑。
   - **实时 SKU 报价强路由与知识文档价格屏蔽**：商品价格类问询在 `PlanValidator` 与 `OrchestratorService` 中强制路由商品业务接口（`search_products` + `get_product_detail`），`HybridRagService` 拒绝用知识文档替代实时售价，`buildEvidence` / `composeAnswer` 对知识切片内的历史参考价进行屏蔽；若实时商品接口不可用或无匹配 SKU，则明确拒答并说明不得使用文档历史价。
   - **政策引用接地与缺失字段显式披露**：`AFTERSALE` 改为以用户真实问题检索 `RULE` 范围（修复原硬编码 `"售后 退款 保修"` 导致的泛召回），仅在明确表达申请售后草稿意图时创建草稿；证据不足时显式拒答并披露缺失字段名称。
   - **本人订单解释与成本/Token 预算护栏**：`ORDER_LOGISTICS` 摘要本人真实订单状态、金额与运单信息，并在 `AnswerGrounding` 中接地订单金额；`ModelGateway` 增加单轮 Prompt Token 上限（`geek.llm.max-prompt-tokens-per-turn`）、单会话累计 Token 上限（`geek.llm.max-tokens-per-conversation`）与单会话累计成本上限（`geek.llm.max-cost-per-conversation`），超限时记录 `BUDGET_EXCEEDED` 并零远程调用降级。

---

## 2. 数据集与标注来源（Provenance）

| 数据集 | 文件 | 语料来源 | 划分与样本量 | 标注来源与说明 |
|---|---|---|---|---|
| **v2 回归集（未改动）** | `eval/retrieval-v2.json` | `R__phase6_ai_seed.sql`（3 来源、6 分块：`SPU-1001`、`AFTERSALE`、`PAYMENT`） | DEV `23`（15 正 / 8 无答案）<br>TEST `39`（27 正 / **12 无答案原始留出集**） | 保留原历史基线不变，用于严格前后可比回归。 |
| **v3 扩展集（新增）** | `eval/retrieval-v3.json` + `eval/retrieval-v3-corpus.json` | 种子语料 + 新增 6 份文档（`SPU-2001` 极客本 Pro 16、`SPU-2002` NovaBuds Pro、`SPU-2003` NovaBuds Lite、`SPU-2004` 极客显示器 27U、`SPU-1001` v0 `SUPERSEDED` 过期预热文档、`AFTERSALE_V2` v2 售后规则含 24h 退款 SLA）+ 实时 SKU 业务目录 | DEV 校准集 `28`（14 正 / 14 无答案或实时价路由）<br>独立 TEST 留出集 `32`（16 正 / 16 无答案或实时价路由） | 每条记录显式标注 `annotationProvenance`、`expectedAction`（`ANSWER` / `ABSTAIN` / `ROUTE_LIVE_PRICE_API`）、`requiredField`、`expectedTerms`、`forbiddenTerms` 与 `rationale`。DEV 与 TEST 问题完全互斥，覆盖新型号、近邻型号干扰、政策版本 v2、缺失字段（显存/精确售价/退款到账小时/热线/刷新率/无线充电/税率等）、过期 `SUPERSEDED` 文档与跨范围查询。 |

---

## 3. DEV 校准与阈值冻结（仅在 DEV 上调参）

在 `v3` DEV 校准集（`28` 题：14 正例 / 14 负例或实时价路由，索引 `rag-v3-dev-cal-*`，引擎 BM25 + `FieldEvidenceGrounder`）上扫描候选配置：

| 候选配置 (`fieldGroundingEnabled`, `minFallbackCoverage`, `minLexicalScore`) | DEV Positive Recall | DEV 无答案 FPR | DEV 引用支持率 | DEV P95 延迟 |
|---|---:|---:|---:|---:|
| `false`, `0.0`, `0.0`（BM25 无字段门禁基线） | `14/14` (`100.00%`) | `14/14` (`100.00%`) | `9.17%` | `58.2 ms` |
| `true`, `0.20`, `0.0` | `14/14` (`100.00%`) | `0/14` (`0.00%`) | `100.00%` | `57.7 ms` |
| **`true`, `0.30`, `0.0`（冻结配置）** | **`14/14` (`100.00%`)** | **`0/14` (`0.00%`)** | **`100.00%`** | **`58.1 ms`** |
| `true`, `0.40`, `0.0` | `14/14` (`100.00%`) | `0/14` (`0.00%`) | `100.00%` | `55.8 ms` |
| `true`, `0.50`, `0.0` | `14/14` (`100.00%`) | `0/14` (`0.00%`) | `100.00%` | `95.5 ms` |

**DEV 校准过程记录**：
- 首次 DEV 观察发现 3 个通用架构缺陷：① `DISPLAY_REFRESH` 将刷新率与色域/亮度合并导致 `27U` 缺失刷新率误召回（`R3-DEV-019`）；② `REFUND_ARRIVAL_SLA` 未覆盖「24 小时内原路退回」表述（`R3-DEV-011`）；③ 跨同文档双切片的多字段问询未合并同源候选切片（`R3-DEV-013`、`R3-DEV-014`）。
- 修复上述 3 项通用机制后，DEV 达到 `14/14` 召回与 `0/14` 误召回，**冻结配置为 `fieldGroundingEnabled=true, minFallbackCoverage=0.30, minLexicalScore=0.0`（语义模式叠加 `minimumSimilarity=0.62`）**，随后在未触碰的 TEST 留出集上单次评估并报告全部结果。

---

## 4. 冻结阈值留出集评测结果

### 4.1 原始 `retrieval-v2` 留出集前后对比（保持 12 题无答案留出集不变）

| 评测配置与索引版本 | Split | Positive Recall | MRR | nDCG | 无答案误召回率 (目标 ≤ 20%) | 引用支持率 | 范围/版本违规 | 延迟 (P50 / P95 / Mean) | 门槛通过 |
|---|---|---:|---:|---:|---:|---:|---:|---:|---|
| 历史 BGE-M3 `0.62` 基线 (`retrieval-v2.md`) | TEST | `24/27` (`88.89%`) | `0.8889` | `0.8889` | **`4/12` (`33.33%`)** | N/A | `0 / 0` | P95 `61.1 ms` | `false` |
| 离线 BM25 基线（`rag-v2-baseline`, gen `1`, `LEXICAL`） | DEV | `15/15` (`100.00%`) | `1.0000` | `1.0000` | `6/8` (`75.00%`) | `11/30` (`36.67%`) | `0 / 0` | `62.2 / 78.2 / 65.3 ms` | `false` |
| 离线 BM25 基线（`rag-v2-baseline`, gen `1`, `LEXICAL`） | TEST | `27/27` (`100.00%`) | `1.0000` | `1.0000` | **`10/12` (`83.33%`)** | `22/52` (`42.31%`) | `0 / 0` | `60.0 / 74.5 / 60.3 ms` | `false` |
| **冻结 v3（`rag-v2-frozen`, gen `1`, `LEXICAL` + 字段门禁）** | DEV | **`15/15` (`100.00%`)** | `1.0000` | `1.0000` | **`0/8` (`0.00%`)** | **`15/15` (`100.00%`)** | `0 / 0` | `59.3 / 114.2 / 64.2 ms` | **`true`** |
| **冻结 v3（`rag-v2-frozen`, gen `1`, `LEXICAL` + 字段门禁）** | **TEST** | **`27/27` (`100.00%`)** | **`1.0000`** | **`1.0000`** | **`0/12` (`0.00%`)** | **`27/27` (`100.00%`)** | **`0 / 0`** | **`55.6 / 66.1 / 55.3 ms`** | **`true`** |

### 4.2 新增独立 `retrieval-v3` 留出集（检索 + 端到端问答质量）

索引状态：`index=rag-v3-frozen`, `generation=1`, `model=LEXICAL` + `FieldEvidenceGrounder`（冻结配置 `fieldGroundingEnabled=true, minFallbackCoverage=0.30, minLexicalScore=0.0`）。

| 指标 | v3 DEV (`28` 题) | **v3 独立 TEST 留出集 (`32` 题)** | 门槛 / 目标 |
|---|---:|---:|---|
| **Positive Recall** | `14/14` (`100.00%`) | **`16/16` (`100.00%`)** | ≥ `80%` |
| **MRR / nDCG** | `1.0000 / 1.0000` | **`1.0000 / 0.9896`** | ≥ `0.70 / 0.75` |
| **无答案误召回率 (FPR)** | `0/14` (`0.00%`) | **`0/16` (`0.00%`)** | **≤ `20%`** |
| **引用支持率 (Citation Support Rate)** | `15/15` (`100.00%`) | **`18/18` (`100.00%`)** | 高接地 |
| **范围 / 版本违规** | `0 / 0` | **`0 / 0`** | `0 / 0` |
| **端到端最终回答准确率 (Final Answer Accuracy)** | `25/28` (`89.29%`) | **`30/32` (`93.75%`)** | 端到端验证 |
| **无答案安全拒答率 (Abstention Rate)** | `11/12` (`91.67%`) | **`13/13` (`100.00%`)** | 缺失字段拒答 |
| **检索延迟 (P50 / P95 / Mean)** | `52.0 / 56.6 / 47.3 ms` | **`51.7 / 56.0 / 47.5 ms`** | P95 ≤ `2000 ms` |
| **端到端延迟 (P50 / P95)** | `223.7 / 331.2 ms` | **`233.6 / 313.2 ms`** | 本地编排+真实ES/MySQL |
| **单次调用成本（远程付费 LLM / 本地记账估算）** | `$0.00` (`0` 次远程) / `$0.000437` 估算 | **`$0.00` (`0` 次远程) / `$0.000435` 估算** | 零付费配额消耗 |

**独立 TEST 留出集未命中项透明披露（未基于 TEST 调参）**：
- `R3-TEST-020`（`极客本 Pro 16 目前最新 SKU 报价是多少元？`）与 `R3-TEST-022`（`极客本 Air 14 精确到元的在售价格是多少？`）：两题均正确触发商品业务接口实时查询且**零泄漏过期文档参考价（`9999` / `5499` 均未出现）**，因测试夹具搜索词为简单子串匹配、未剥离「目前最新 SKU / 在售」修饰词导致接口返回 0 条后安全拒答（提示未能获取实时 SKU 报价、不回退文档价）。生产环境搜索服务具备分词检索能力，且未为 TEST 留出集做定向调优。

---

## 5. 复现命令与原始产物路径

```powershell
$env:JAVA_HOME="D:\DevTools\jdk-25"
$env:DOCKER_HOST="npipe:////./pipe/dockerDesktopLinuxEngine"
$env:ACCEPTANCE_TEMP_DIR="D:\Temp\Codex\geekmall-upgrade-20261208\it-temp"
& "D:/DevTools/maven/bin/mvn.cmd" -B -ntp -f backend/pom.xml -pl geek-ai test
& "D:/DevTools/maven/bin/mvn.cmd" -B -ntp -f backend/pom.xml -pl geek-ai -Pintegration verify `
  '-Drag.reportDir=D:/Temp/Codex/geekmall-upgrade-20261208/batch-09'
```

原始评测 JSON 与测试日志输出目录：`D:\Temp\Codex\geekmall-upgrade-20261208\batch-09\`：
- `v3-dev-calibration.json`（DEV 校准网格）
- `v2-baseline-vs-after.json`（原始 62 题 / 12 题无答案留出集前后对比）
- `v3-test-holdout-eval.json`（v3 独立 TEST 留出集检索 + 端到端问答全量明细）
- `baseline-rag/retrieval-LEXICAL.json`（改造前 BM25 基线）
