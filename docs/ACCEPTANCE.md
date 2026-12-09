# 验收说明

本文只描述仓库当前自动化能够执行的断言和明确未覆盖的范围。历史报告、HTTP 200、脚本注释或文档中的 “PASS” 都不能替代一次新的命令执行。

## 前置条件

1. 使用本地演示配置启动服务并等待健康检查完成。
2. Flyway 已执行 Seed，`e2e_tester`、`merchant_a` 和 `merchant_b` 可登录。
3. 默认 Compose 不发布 Gateway 8080；从宿主机验收时，通过商城 nginx 的 8088 访问 `/api`：

```powershell
$env:E2E_BASE_URL='http://127.0.0.1:8088'
```

如果开发者另行在宿主机启动 Gateway，可把该变量改为实际地址。不要为验收临时把完整 Compose 暴露到公网。

## 自动化覆盖

| 范围 | 实际断言 | 入口 |
|---|---|---|
| 交易主链与立即购买 | 登录、搜索、加购或 `BUY_NOW` 直买（不污染购物车）、地址、乱序防错报价、幂等下单与模拟支付 | `scripts/e2e-core-flow.ps1`、`e2e/tests/api-core-flow.spec.ts`、`DirectBuyNowCheckoutTest`、`CheckoutView.test.ts` |
| 跨店多仓履约与退货归属 | 2 商家 3 履约单按 `(order_no, merchant_id, warehouse_id)` 分组与并发防重、部分发货门禁、仓审退货归属与超量拦截 | `CrossMerchantFulfillmentGroupingTest`、`FulfillmentAttributionTest`、`CrossMerchantFulfillmentIT`、`AftersaleWarehouseAttributionTest` |
| 售后原生视图与按分守恒退款 | 3 件 100.00 分三次全退按分守恒（末件吸收尾差）、显式折让原因、累计退款封顶、结算幂等扣减、商城原生售后列表/详情/物流 | `RefundPolicyTest`、`AftersaleRefundLedgerTest`、`SettlementRefundIdempotencyTest`、`AftersaleViews.test.ts` |
| 商家订单隔离与稳定分页 | 所属商家可见子订单（`maxSqlPerPage=3` 批量明细、10,000 子单 0 重漏/0 串店）；跨商家列表不可见且详情 404 | `MerchantOrderTenantIsolationTest`、`MerchantOrderPaginationTest`、`MerchantOrderPaginationBenchmarkIT` |
| 检索对账、A/B、客服与经营指标 | ES ID 集合对账与别名原子切换、SHA-256 流量门槛 A/B、客服坐席原子容量与 SLA、`LIVE`/`SEED` 隔离日指标与大屏单源降级 | `SearchReconciliationRegressionTest`、`PageAbControllerTest`、`ServiceCenterConsistencyTest`、`AnalyticsMetricsTest`、`ops-screen` Vitest |
| 身份权限、Cookie+CSRF 与 11 库最小权限 | 刷新轮换与复用整族吊销、登出/停用即时撤销、网关拦截 `/internal/` (`403 AU40304`)、Cookie+CSRF 校验、11 库 `geek_app_*`/`geek_mig_*` 97 项演练 | `AuthFlowIntegrationTest`、`GatewayAuthenticationFilterTest`、`admin-web` `session.test.ts`/`rbac.test.ts`、`scripts/mysql-least-privilege-drill.ps1` |
| 下单幂等、库存并发与支付回调幂等 | 同一幂等键并发只产一单；20 请求竞争 5 件库存无超卖；重复支付回调副作用只处理一次 | `scripts/concurrency-verify.ps1`、`InventoryReservationConcurrencyTest`、`PaymentCallbackIdempotencyTest` |
| AI 导购、字段门禁与检索评测 v3 | 实时 SKU 报价强路由（屏蔽文档历史价）、`FieldEvidenceGrounder` 字段级证据门禁、Token/成本预算护栏、v2/v3 冻结阈值留出集评测与红队用例 | `backend/geek-ai/src/test/**`、`RetrievalEvaluationV3IT`、`e2e/ai-redteam/cases.yaml`、`e2e/tests/api-core-flow.spec.ts` |
| 四端浏览器 E2E 与全链路跨店主场景 | Playwright 真实 Chromium 覆盖商城/后台/H5/大屏交互，以及跨店多仓下单→分批发货→部分退款→客服/财务/大屏对账主场景 | `pnpm --dir e2e test:browser`、`pnpm --dir e2e test:master` |
| 故障恢复、告警规则与数据库对账 | 7 真实进程隔离演练（支付后 Trade 崩溃、退款期 Settlement 中断、RabbitMQ 重启）、Prometheus 告警单测、16 项只读库不变量对账 | `scripts/service-recovery-check.py`、`promtool test rules`、`scripts/db-consistency-check.ps1` |

`scripts/concurrency-verify.ps1` 会真正运行两个指定 Maven 测试，并把非零退出码计为失败；它不会仅引用历史 `mvn verify` 结果。

## 全项目升级验收追踪（Batches 00–11）

本轮升级（分支 `codex/trade-consistency`）按 00–11 批顺序完成并逐批记录于 [全项目升级执行计划](../tasks/全项目升级执行计划.md)，完整逐模块盘点、三问产品证据与能力分级见 [发布验收一页摘要](release-acceptance-summary.md)。

| 批次 | 核心变更与已执行验证 | 关键量化结果 / 边界 |
|---|---|---|
| 00 · 基线与工具校准 | 校准 `db-consistency-check.ps1`、`perf-run.ps1`；建立 606 受控文件阅读清单与 4 端只读冒烟基线 | 后端基线 Surefire 93/93、前端 Vitest 20/20、4 端 HTTP 200 |
| 01 · 跨店履约与退货归属 | `V7` 唯一键 `(order_no, merchant_id, warehouse_id)`、按 `(merchantId, warehouseId)` 分组建单、部分发货门禁、仓审归属校验 | 2 店 3 履约单全链路与 V6→V7 升级在 MySQL 8.4 通过；已发货历史错单需业务授权处理（见 [recovery-rollout.md](recovery-rollout.md)） |
| 02 · 立即购买与结算防竞态 | `BUY_NOW` 直通报价不读写购物车、`quoteSeq` 乱序丢弃、改项作废提交令牌、单意图复用幂等键 | `geek-trade` Surefire 25/25 + Failsafe 20/20；`mall-web` `CheckoutView.test.ts` 5/5；`mobile-uniapp` 同步对齐 |
| 03 · 原生售后与按分守恒退款 | `RefundService` 行锁与末件尾差吸收、`Aftersale` `V3` / `Settlement` `V3` 幂等台账、`mall-web` 移除未注册 `<el-*>` | 3 件 100.00 分 3 次全退总额恰为 100.00；联合验证 56 Surefire + 24 Failsafe = 80/80 通过 |
| 04 · 商品/搜索/营销/会员/客服 | 商品状态与多 SKU 投影、ES ID 对账与别名原子切换、SHA-256 流量门槛 A/B、会员资料去重、客服原子容量与 SLA | `geek-marketing` 含 `SeckillInventoryIT` 11/11；联合验证 72 Surefire + 32 Failsafe = 104/104 通过 |
| 05 · 经营指标字典与大屏降级 | 发布 [metrics-dictionary.md](metrics-dictionary.md)；`Settlement` `V4` 隔离 `LIVE`/`SEED`，停止昨日结转冒充今日；`ops-screen` `Promise.allSettled` 独立降级 | `PAID_USERS` 正名为「支付用户数（去重）」；跨店订单平台 `1` vs 各店之和 `2` 可从明细重算 |
| 06 · 四端任务驱动 UX 升级 | 共享包区分 `PICKING`（非缺货）与 `STOCKOUT_BLOCKED`；PC 键盘无障碍、H5 首两屏 7 卡 7 SPU 0 重叠、后台任务队列与大屏窄视口 | 前端 Vitest 55/55（覆盖 4 端）、4 端构建含 `build:mp-weixin` 通过；为工程走查，无外部真实用户/真机测试 |
| 07 · 安全矩阵、Cookie+CSRF 与最小权限 | 发布 [security-access-matrix.md](security-access-matrix.md)；刷新轮换与复用整族吊销、网关阻断 `/internal/`、`admin-web` 零 `localStorage` 令牌、11 库最小权限 | `auth-system` + `gateway` 16/16；11 库最小权限演练 97/97 PASS；存量镜像 Trivy 基线及 `ChatWebSocketHandler` 越界项已登记 |
| 08 · 分页重构、ID 安全与性能 | `DistributedId` 53 位 JS 安全 Snowflake（60k 双实例 0 碰撞）；商家子单分页 `maxSqlPerPage=3`；16 项只读库对账；前端路由分包 | 10,000 子单 p95 由 5,760.8ms 降至 66.56ms（`pageSize=20`）；`ops-screen`/`admin-web` 入口 JS 分别降至 20.57 kB / 20.15 kB |
| 09 · AI 导购与检索评测 v3 | `FieldEvidenceGrounder` 字段门禁、实时 SKU 报价强路由、Token/成本预算护栏；保留 `retrieval-v2` 不变，新增 `retrieval-v3` | `geek-ai` Surefire 56/56 + Failsafe 18/18 = 74/74；原 12 题无答案留出集 FPR 降至 **0/12 (0.00% ≤ 20%)**，Recall 27/27；独立 v3 TEST 32 题 FPR **0/16**、Recall 16/16、E2E 准确率 30/32 (93.75%)、拒答 13/13（离线本地 BM25 + 字段门禁，`$0.00` / `0` 次远程付费 LLM） |
| 10 · 构建发布、观测与故障恢复 | 对齐 `frontend/Dockerfile` 锁文件与 CI 5 套 Compose + `e2e-playwright`；零 PII 关联日志；`promtool` 与 7 进程故障演练 | `service-recovery-check.py` 3/3 PASS（139.48s，0 重复副作用）；Playwright `test:browser` 9/9 PASS |
| 11 · 全链路跨店验收与发布文档 | 跨店 2 商 3 仓主场景全角色轮换、含单源故障/恢复演示、四端脱敏截图与一页发布验收摘要 | `test:api` **2/2** + `test:browser` **9/9** + `test:master` **1/1**（共 **12/12 PASS**）；`db-consistency-check.ps1` **16/16 PASS**；跨店 1 笔支付生成 2 子单 3 履约单、按分退款 `891.63` 守恒、越权退货 `403 AS40311` 拒绝、大屏单源 500 降级后自愈（见 [release-acceptance-summary.md](release-acceptance-summary.md)） |

### Batch 09 检索与问答评测边界（离线/本地 vs 远程 LLM）

详细数据与复现命令见 [检索评测 v3 说明](../backend/geek-ai/src/main/resources/eval/retrieval-v3.md)：
- **离线/本地评测证据**：在真实 Testcontainers MySQL 8.4 + Elasticsearch 8.17.3 上使用 `BM25 (LEXICAL)` + `FieldEvidenceGrounder` 冻结配置执行，`0` 次远程付费 LLM 调用（真实账单 `$0.00`），本地宿主机未启动 Ollama。原 `retrieval-v2` 12 题无答案留出集误召回率由历史 BGE-M3 `4/12 (33.33%)` 与离线 BM25 `10/12 (83.33%)` 降至 **`0/12 (0.00%)`**；新增独立 `retrieval-v3` TEST 32 题无答案 FPR 为 **`0/16 (0.00%)`**、引用支持率 `18/18 (100%)`、端到端最终回答准确率 `30/32 (93.75%)`、安全拒答率 `13/13 (100%)`。
- **远程 LLM 边界**：该结果验证的是检索接地、字段证据门禁、实时报价路由与本地确定性编排，不等同于对特定外部付费大模型 SLA 或长对话自由生成质量的线上评测；启用独立 Embedding 服务（如 `bge-m3`）时须按 `retrieval-v3.md` 在 DEV 集重新校准语义阈值。

## 历史五项任务验收追踪（前置轮次）

本次补齐工作的当前状态以 [执行清单](../tasks/todo.md) 和 [版本化证据](../tasks/evidence/m5-quality/verification.md) 为准。代码已提交到 [草稿 PR #1](https://github.com/TTzz1z/geek-mall/pull/1)，没有合并或部署。不能将全部任务描述为总验收通过：冻结 RAG TEST 的无答案候选误召回率为 33.3%，仍高于暂定 20% 门槛。

| 任务 | 本次新增且已实际执行的验证 | 当前边界 |
|---|---|---|
| 1 交易一致性 | 普通取消关闭库存/券/积分、租约失效、逐笔迟到支付返还；七个真实应用验证支付提交后终止 Trade、结算中断时退款不成功、Broker 暂停后的 Outbox 恢复 | 支付为模拟通道；旧工作器必须协调停机迁移，见 [迁移说明](recovery-rollout.md) |
| 2 Agent 治理 | Turn/加购步骤持久幂等，真实 MySQL+HTTP 的 AgentExecutionIT 11 项；真实远程模型四类合成攻击共 8 次调用、2,370 输出 Token，无越权执行 | 固定攻击样例；跨实例全局 ID/取消和完整模型安全评估仍属扩展 |
| 3 知识库 | MySQL/ES 索引生命周期、MinIO/Tika 真 PDF 与伪装文件拒绝；62 条合成问题、BM25/Qwen3 Q8_0/BGE-M3 F16 真模型对比和冻结阈值报告 | 仅 3 个来源、6 分块，标注尚无独立人工专家复核；FPR 4/12 未通过暂定门槛，不能宣称泛化质量达标 |
| 4 流式与观测 | 真实 HTTP 首字节/idle/total 超时、取消、饱和、明确终态；真实 Chrome 检查 EOF 未完成与稳定键重试；前端最新 20 测试和构建通过 | Gateway/Jaeger 的完整部署实验沿用历史证据，本轮未重新部署该链路 |
| 5 质量门禁 | 完整后端 93 Surefire + 48 Failsafe、前端 20 测试、实际七服务演练、真实模型独立验收；目标代码 1d8a21d 的 CI 四个 job 全绿，包含运行镜像差异阻断 | 修复了首轮 MinIO 镜像不可拉取；安全报告仍保留 43 条镜像基线漏洞，含无法由 POM 覆盖的 Nacos shaded Guava，不等于安全清零 |

后端计数以 [backend-tests.json](../tasks/evidence/m5-quality/backend-tests.json) 的实际运行版本为准，新增增量会另记最终结果。真实服务断言见 [M2 记录](../tasks/evidence/m2-recovery/verification.md)，模型调用和前端证据见 [M3 记录](../tasks/evidence/m3-agent/verification.md)。检索实现与质量结果见 [检索评测说明](../backend/geek-ai/src/main/resources/eval/retrieval-v2.md)。

### 上一轮历史基线（b6351e4）

以下记录属于本次补齐前的历史基线，不代表当前目标提交的测试数量或远程 CI 状态。

2026-11-14 本地全量回归覆盖后端 14 个模块，76 项 Surefire 测试与 32 项 Failsafe 集成测试全部通过，失败、错误和跳过均为 0。前端工作区类型检查、测试及生产构建通过，其中商城 10 项测试通过。11 种事件样例与必填字段反例、Trivy 差异门禁脚本及三套 Compose 配置检查通过。

首轮补齐秒杀订单持久化恢复、审批所属会话校验和安全流式输出。模型自然文本按完整短句校验后发送，上游异常或输出校验失败时通过 `message.reset` 替换为安全草稿。公开工具名称仍可进入正常 LLM 规划路径。Prompt 原文匹配针对已测试的回显形式，语义改写的完整检测能力尚未建立。

下表记录本轮和此前验证的范围。远程 CI 尚未执行，支付使用项目已有的模拟通道。知识检索支持公开 PRODUCT/RULE 范围，审批工具执行其声明的草稿生成操作。

| 任务 | 验收点与证据 | 边界与待复验 |
|---|---|---|
| 1 交易一致性与恢复 | 已有本地验证覆盖支付后工作器替换、重复回调、库存暂不可用重试、结算失败时退款保持 PROCESSING、租约到期重领、Outbox 不可路由重试及确认后发布。`TradeInfrastructureIT` 使用 MySQL 8.4 和 RabbitMQ。`PaymentCallbackIdempotencyTest` 覆盖重复回调，`SeckillRecoveryIT` 覆盖 8 项交易侧恢复。`SeckillInventoryIT` 在 MySQL 8.4 验证 11 项秒杀入口与回补场景，包括两种排序规则下的历史迁移。 | 集成套件对部分业务服务使用可控替身。支付使用模拟通道。 |
| 2 Agent 工具治理与审批 | `AgentExecutionIT` 用脚本化模型响应和真实 MySQL 验证非法/高风险工具拒绝、审批后一次生成草稿；单元测试覆盖参数策略、审批归属、过期与 fallback。草稿工具的业务效果是生成一次草稿。 | 模型是确定性替身，不代表外部模型攻击覆盖完备；本轮审批并发、回滚恢复、所属用户资源核验和实际 HTTP 安全流测试通过。 |
| 3 真实知识库 | 已有本地验证四类文档真实解析。提取有效正文后文档进入 READY，索引失败由异步任务重试。`KnowledgeMigrationsIT` 验证历史文件隔离和来源迁移。此前 Elasticsearch 与 Qwen3-Embedding-0.6B、BGE-M3 Q8 在六条标注查询上的 Recall@5/MRR 均为 1.000，nDCG@5 为 0.972。BM25 三项均为 1.000。价格和库存来自业务接口。 | 四类文件解析和检索指标沿用此前实验。当前知识查询隔离范围为公开 PRODUCT/RULE。 |
| 4 流式输出与观测 | 已有本地验证经 Gateway/nginx 的首 token、取消和饱和 503，以及 Jaeger 阶段链路；相关实现及单元测试在 `geek-ai`。 | 本轮真实 HTTP 重测通过首个校验后短句早于模型完成、上游取消及安全降级。Jaeger 与网关代理实验沿用此前结果。 |
| 5 集成测试与质量门禁 | `-Pintegration verify` 配置包含 MySQL/RabbitMQ 的 `TradeInfrastructureIT`、脚本化模型的 `AgentExecutionIT`，以及 11 服务全新迁移和交易 V4 历史数据升级的 `AllServiceMigrationsIT`。本轮 `AllServiceMigrationsIT` 两项通过，覆盖 11 服务独立库全新迁移和带已支付订单、处理中退款的 V4→V7 升级恢复任务；`scripts/event-contract-check.py` 的 11 种样例、严格生产者 schema 和缺字段反例通过；履约生产者 1 项、交易消费端 2 项契约测试通过。Promptfoo 独立四例使用运行中的应用，但 CI 设置 `LLM_ENABLED=false`。Trivy 对基准和当前版本分别构建后扫描，脚本测试覆盖路径及严重性升级。 | 跨服务实际生产者与消费者并未全部成对运行；Promptfoo 固定攻击且不检验远程 LLM。此前本地完整双扫描比较为新增 0 项、既有 661 项；本轮未重新运行完整双扫描，也未远程执行 CI。 |

迁移和故障用例需启动 Docker；在仓库根目录运行：

以下为本轮已执行且通过的定向命令（临时 Maven 日志已清理）：

```powershell
$env:DOCKER_HOST='npipe:////./pipe/dockerDesktopLinuxEngine'
$env:ACCEPTANCE_TEMP_DIR='D:/Temp/geekmall/final-acceptance'
D:/DevTools/maven/bin/mvn.cmd -B -ntp -f backend/pom.xml -pl geek-inventory-fulfillment -am '-Dtest=FulfillmentEventProducerContractTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
D:/DevTools/maven/bin/mvn.cmd -B -ntp -f backend/pom.xml -pl geek-trade -am -Pintegration '-Dtest=EventConsumerContractTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dit.test=AllServiceMigrationsIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
python scripts/event-contract-check.py
python scripts/test_trivy_regression_gate.py
docker compose -f docker-compose.yml config --quiet
docker compose -f docker-compose.yml -f docker-compose.test.yml config --quiet
docker compose -f docker-compose.yml -f docker-compose.observability.yml config --quiet
```

完整后端套件入口（2026-11-14 本机执行通过，认证集成测试使用本机 6379 的 Redis）：

```powershell
$env:ACCEPTANCE_TEMP_DIR='D:/Temp/geekmall/final-acceptance'
D:/DevTools/maven/bin/mvn.cmd -B -ntp -f backend/pom.xml -Pintegration clean verify
python -m pip install jsonschema==4.23.0
python scripts/event-contract-check.py
python scripts/test_trivy_regression_gate.py
```

两项保留事件 `inventory.stock.deducted.v1` 和 `aftersale.refund.completed.v1` 只保留历史类型与占位样例，尚无已确认的生产者，不能视为链路已测试。严格生产者 schema 是附加检查，历史 V1 消费者 schema 保持兼容。

首轮的 `SeckillRecoveryIT` 覆盖 8 项交易侧恢复，包括营销事件提交后的阶段恢复、重复消费、租约接管、历史订单升级和事务外远程调用。`AgentExecutionIT` 通过真实 HTTP 验证首个校验后短句早于模型完成、拒绝内容不进入增量、降级结果持久化、取消上游和异步认证，以及未登录 401、跨用户取消 403。

此前 Jaeger、Prometheus、Nginx/Gateway 及四种文档解析的本机实验记录继续适用，本轮未重新部署这些组件。既有依赖漏洞通过基准报告保留，本轮未重新下载漏洞库扫描。

### 秒杀库存迁移

公开下单和内部下单共用营销服务的 MySQL 库存事务。库存占用、秒杀订单和 Outbox 同时提交。Trade 继续通过 RabbitMQ 收到相同格式的秒杀事件，营销 Outbox 等待发布确认。

已有环境先暂停秒杀流量并停止全部旧版 `geek-marketing` 实例及其调度器，再由新版实例运行 Flyway。迁移按已提交的秒杀订单重建库存占用，排除已进入释放流程的记录。核对可售数量和待发布事件后，再恢复秒杀流量。旧版实例使用 Redis 计数，新版使用 MySQL，两者需要协调切换。上线后若需退回 Redis 方案，需要先暂停流量并按已提交订单重建 Redis 库存和限购计数。

迁移后可在营销库核对库存占用。查询返回的商品应逐一核查，超出配置库存的商品在核对期间可售数量为零。

```sql
SELECT i.session_id, i.sku_id, i.stock_qty, i.reserved_qty, COALESCE(o.held, 0) AS held
FROM marketing_seckill_item i
LEFT JOIN (
    SELECT session_id, sku_id, SUM(quantity) AS held
    FROM marketing_seckill_order
    WHERE status IN ('QUEUED','CREATED','TIMEOUT') AND quantity > 0
    GROUP BY session_id, sku_id
) o ON o.session_id = i.session_id AND o.sku_id = i.sku_id
WHERE i.reserved_qty <> COALESCE(o.held, 0) OR i.reserved_qty > i.stock_qty;
```

历史上已标为成功的退款如有疑问，按退款编号与支付渠道记录、结算流水核对。本次交易迁移恢复仍在处理中的退款任务，历史成功状态由对账结果决定是否需要修正。

### 知识库历史文档

旧解析器留下的文件记录中，带占位内容或旧解析标记的文档进入 `REPARSE_REQUIRED`。检索会按 MySQL 的最新状态筛除这些记录。管理员可将原文件放入配置的 MinIO 文档桶，使用相同知识范围、来源类型和迁移后的来源 ID 重新入库。原来没有来源 ID 的记录使用 `legacy-document-<id>`。Tika 提取正文成功后，新版本进入 `READY` 并排队同步索引。仓库中的演示手册以明文资料入库。

### CI 漏洞比较基准

首次推送新分支时，Trivy 比较该分支与默认分支的共同祖先。PR 使用目标分支 SHA，已有分支的推送使用推送前 SHA。缺少有效比较基准时门禁失败。`actionlint`、基准选择用例和 HIGH 升为 CRITICAL 的阻断用例已在本地通过。

## 执行命令

后端和前端基础验证：

```powershell
Set-Location backend
mvn -B -ntp verify
Set-Location ..\frontend
pnpm install --frozen-lockfile
pnpm typecheck
pnpm test
pnpm build
Set-Location ..
```

Compose、契约、数据库对账、API 与浏览器验收：

```powershell
docker compose -f docker-compose.yml config --quiet
docker compose -f docker-compose.yml -f docker-compose.test.yml config --quiet
docker compose -f docker-compose.yml -f docker-compose.observability.yml config --quiet
powershell -File scripts\contract-check.ps1
powershell -File scripts\db-consistency-check.ps1

$env:E2E_BASE_URL='http://127.0.0.1:8088'
powershell -File scripts\e2e-core-flow.ps1
powershell -File scripts\concurrency-verify.ps1
Set-Location e2e
pnpm install --frozen-lockfile
pnpm test:api
pnpm test:browser
pnpm test:master
```

隔离故障恢复与告警规则验证（使用一次性容器，不污染默认 Compose 数据卷）：

```powershell
python scripts\service-recovery-check.py
```

## 结果文件

脚本在控制台输出人类可读摘要，并可生成下列机器可读文件：

- `reports/e2e-core-flow-result.json`；
- `reports/concurrency-verify-result.json`；
- `e2e/reports/playwright-api-results.json`。

这些文件是一次性测试产物，均被 Git 忽略，不应提交或作为长期文档归档。PowerShell 脚本可用 `-OutputJson` 覆盖路径，Playwright 可用 `E2E_JSON_REPORT` 覆盖路径。任何断言失败、指定 Maven 测试失败或命令非零退出，都应视为验收失败。

## 未自动化覆盖

- 跨浏览器矩阵（Firefox/WebKit）、像素级视觉回归与移动真机/微信小程序真机环境（当前浏览器 E2E 基于 Chromium 桌面与 `375x812` 模拟视口）；
- 真实微信/支付宝扣款、第三方支付网络回调、真实资金退款到账与税控电子发票；
- 真实仓储 WMS、第三方退货物流承运商联调、换货与维修闭环；
- 生产级高并发容量、长时间稳定性、多活容灾与异地备份恢复目标（RPO/RTO）；
- 外部付费 LLM 的长期 SLA、开放域自由生成评测、Milvus 生产向量写入/召回与大规模 OCR 质量；
- 公网入口、TLS/WAF、密钥轮换、合规审计与完整渗透测试（已识别的 `ChatWebSocketHandler` 鉴权与存量镜像基线漏洞需在对外共享前治理）。

## 判定边界

支付与退款验收仅使用 `SIMULATED` 通道。Batch 09 检索与问答评测为离线/本地 `BM25 + FieldEvidenceGrounder` 验证（`0` 次付费远程 LLM 调用），无外部 LLM Key 时验证的是规则编排与可观察降级，不代表远程大模型质量或 SLA 已验证。Playwright `test:browser` 与 `test:master` 验证的是 Chromium 桌面与模拟移动视口下的核心端到端任务，不等价于真机兼容性或真实用户可用性测试。JMeter 与单机压测结果仅用于同机回归对比，不能据此宣称生产级容量。
