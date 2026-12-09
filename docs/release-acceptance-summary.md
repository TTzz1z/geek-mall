# Geek Mall 发布验收一页摘要（Release Acceptance Summary）

> **分支 / 范围**：`codex/trade-consistency`（Batches 00–11 全项目升级）｜ **运行模式**：本地演示闭环（模拟支付 `SIMULATED`、离线/本地 AI 检索门禁、回环 Docker Compose）
> **关联权威文档**：[产品说明](../PRODUCT.md) ｜ [验收说明](ACCEPTANCE.md) ｜ [指标字典](metrics-dictionary.md) ｜ [安全访问矩阵](security-access-matrix.md) ｜ [迁移与恢复](recovery-rollout.md) ｜ [检索评测 v3](../backend/geek-ai/src/main/resources/eval/retrieval-v3.md)

---

## 1. 三个核心产品问题的硬证据回答

| 产品问题 | 结论 | 硬证据（代码、单测/集成与全链路验收） |
|---|---|---|
| **Q1. 买家是否理解最终应付金额与包裹数？** | **是（PC + H5 均已闭环）** | - 商品详情页以明确「销售价」+ 同步优惠条件替代误导「到手价」；`BUY_NOW` 立即购买直通 `CheckoutService`（`cartItemId=0` 不污染购物车，取消后原购物车数量不变）。<br>- 结算页通过 `quoteSeq` 丢弃乱序响应、规格/地址/券/积分变更时作废旧提交令牌，展示最终实付、优惠拆解、可识别收件人及按 `(merchantId, warehouseId)` 拆分的包裹数。<br>- 证据：`geek-trade` `DirectBuyNowCheckoutTest` (5/5)、`mall-web` `CheckoutView.test.ts` (5/5) + `ProductAndNavA11y.test.ts`、`mobile-uniapp` `mobile.test.ts` (6/6，前两屏 7 卡 7 SPU 0 重叠)；Batch 11 跨店主场景 `test:master` (1/1 PASS)：实付 `24194.00`（原价 `24394.00` - 优惠 `200.00` + 运费 `0.00`）、拆 2 商 3 履约单 4 包裹，PC (`8088`) 与 H5 (`8090`, `375x812`) 订单与售后视图与 API 快照一致、0 报错 0 横向溢出。 |
| **Q2. 各商家是否能找到下一件该处理的事（无误报缺货噪声）？** | **是（双商家独立队列与租户隔离）** | - `frontend/packages/business-enums` 明确分离 `PICKING`（「待拣货」，`info`，`isStockout: false`）与 `STOCKOUT_BLOCKED`（「缺货阻断」，`danger`，`isStockout: true`），普通拣货不再计入缺货告警。<br>- `admin-web` `FulfillmentAftersaleView` 按「待拣货 / 待发货 / 待审核 / 待仲裁」分队列展示独立计数并保留筛选与分页位置；后端 `MerchantOrderController` 服务端稳定分页（10,000 子单 `maxSqlPerPage=3`，p95 `66.56ms`，`0` 重漏、`0` 串店）。<br>- 证据：`FulfillmentAttributionTest`、`CrossMerchantFulfillmentIT` (2/2)、`MerchantOrderPaginationBenchmarkIT`、`admin-web` `FulfillmentAftersaleView.test.ts` (21/21)；Batch 11 双商家实跑：`merchant_a` (2001) 与 `merchant_b` (2002) 跨店查单返回 `404 TR40410`、跨店查履约返回 `404 FL40402`；`admin-web` (`8089`) 队列显示 `PICKING` 为「待拣货」且 `stockoutCount=0`、`localStorage`/`sessionStorage` 零令牌。 |
| **Q3. 客服 / 财务能否解释每一分钱（订单行 → 履约 → 部分退款 → 结算 → 日度指标）？** | **是（按分守恒且可从明细重算）** | - **按分守恒退款**：`RefundService` 行锁 + 末件尾差吸收保证 3 件 `100.00` 分三次全退总额恰为 `100.00`；显式折让强制记录 `approve_reason`，任一时刻累计实退 `<=` 订单行实付。<br>- **退货归属与幂等记账**：仓审核验 `(merchantId, orderNo, orderItemId, shippedQty)`，越权归属对库存/售后/结算变动均为 `0`；`Settlement` 按 `refund_no` + `(aftersale_no, order_item_id)` 双重幂等扣减，结算中断重试零重复扣账。<br>- **指标同源可重算**：`geek_settlement` `V4` 严格隔离 `LIVE` 与 `SEED`，禁止昨日结转冒充今日；跨店单平台 `ORDER_COUNT=1` vs 两店各 `1`（`SETTLEMENT_LINE_COUNT=2`）均可从 `settlement_pending_item` 与 `settlement_refund_application` 重算；客服 `OrderAftersaleLookupClient` 按单号联查订单、履约与售后阶段。<br>- 证据：`RefundPolicyTest`、`AftersaleRefundLedgerTest`、`SettlementRefundIdempotencyTest`、`AnalyticsMetricsTest`、`ServiceCenterConsistencyTest`、`db-consistency-check.ps1` (16/16 PASS)；Batch 11 跨店对账：2 件 `1783.26` 退 1 件得 `estimated=approved=actualRefund=891.63`、剩余 `1` 件 `891.63`，Shop B 越权退货被拒 `403 AS40311` 零变更；Shop A 结算 `56196.50 - 2809.81 - 2794.89 = 50591.80`、Shop B `29881.50 - 1494.09 - 0.00 = 28387.41` 分毫不差；实时指标 `ORDER_COUNT +1 (2→3)`、`GMV +24194.00 (48388→72582)`，大屏单源 500 注入后库存卡降级「未知/依赖中断」而 SLA 正常并在 200 后自愈；客服联查定位 `orderStatus=COMPLETED`（透明说明：因 `AftersaleInternalController` 未开放 `GET /api/v1/internal/aftersales/lookup`，售后阶段通过售后 API/UI 直接核验）。 |

---

## 2. 缺少真实用户数据指标的最小验证方案

当前仓库无外部生产流量与真实买家/坐席埋点；对以下两项产品改进，规定后续小流量灰度或内测时的最小验证协议：

| 指标 | 精确计算定义 | 最小样本范围 | 基线采集方式 | 复测与判定协议 |
|---|---|---|---|---|
| **结算完成率（Checkout Completion Rate）** | `submit_order_succeeded / checkout_preview_loaded`（按 `sessionId + source(CART\|BUY_NOW)` 去重，排除 `4xx` 幂等重放） | 连续 7 个自然日或至少 **200 次**独立结算会话（覆盖 PC 与 H5，其中 `BUY_NOW` 不少于 50 次） | 上线前在旧版/对照组通过网关访问日志统计 `/api/v1/trade/checkout/preview` 到 `/api/v1/trade/orders` 转化率及报价报错率 | 切换新版后同口径复测；要求完成率不低于基线（或提升 `>= 3pp`）、过期令牌导致重复扣单为 `0`、乱序报价投诉为 `0` |
| **客服订单/售后定位耗时（CS Lookup Latency）** | 坐席打开工单至首次定位到准确履约/售后/退款状态的时间中位数（P50）与 P95（秒） | **30 个**标准化合成/脱敏工单样本（含 10 笔普通订单、10 笔跨店多仓分批发货、10 笔部分退款/仲裁） | 由 2–3 名测试/运营人员使用旧版分散页面计时完成 30 单定位，记录 P50/P95 及误判率 | 使用新版 `admin-web` 任务队列 + `OrderAftersaleLookupClient` 联查入口同口径复测（交叉顺序避免学习效应）；目标 P50 下降 `>= 30%` 且退款金额解释准确率 `100%` |

---

## 3. 逐模块验证盘点表（Module-by-Module Inventory）

### 3.1 后端 13 模块（Java 21 / Spring Boot 3.3.5）

| 模块 | 最新已验证计数（Surefire / Failsafe） | 关键验证内容 | 已知边界 / 具名阻塞 |
|---|---|---|---|
| `geek-common` | Surefire **7/7** | 53 位 JS 安全 `DistributedId`（60k 双实例 + 16k 重启 0 碰撞） | 单机/≤64 workerId 拓扑验证 |
| `geek-auth-system` | Surefire **6/6**（隔离 Redis） | 刷新轮换、复用整族吊销、登出/停用即时撤销、Cookie+CSRF、日志脱敏 | 运行镜像含 Trivy 基线漏洞（11 CRIT/40 HIGH） |
| `geek-gateway` | Surefire **10/10** | 全路径 `/internal/` 阻断 (`403 AU40304`)、Cookie+CSRF 与 Bearer 双模透传 | 运行镜像含 Trivy 基线漏洞（4 CRIT/40 HIGH） |
| `geek-merchant-product` | Surefire **12/12** | `APPROVED && ON_SALE` 过滤、多 SKU 价格投影、文件上传魔数/ZIP 炸弹校验 | 部分内部接口 `X-Internal-Key` 待切恒定时间比对 |
| `geek-inventory-fulfillment` | Surefire **11/11** + Failsafe **2/2** | V7 `(order_no, merchant_id, warehouse_id)`、2 店 3 履约单、20 并发抢 5 库存、部分发货门禁 | 历史已发货错单需业务授权处理 |
| `geek-search-recommend` | Surefire **5/5** | ES ID 集合对账、临时索引 + `/_aliases` 原子切换、重建期下架追踪 | 推荐为规则/热门基线，无个性化模型训练 |
| `geek-trade` | Surefire **29/29** + Failsafe **21/21** | `BUY_NOW`、跨店分组、按分守恒退款、10k 子单分页 `maxSqlPerPage=3`、11 库 `AllServiceMigrationsIT`、秒杀恢复 | `CheckoutService.preview` 跨 HTTP 持连接已量化待后续拆分；支付为 `SIMULATED` |
| `geek-member` | Surefire **5/5** | 积分不足/关闭释放/幂等、地址本人归属 | 仅本地模拟积分/地址 |
| `geek-marketing` | Surefire **9/9** + Failsafe **11/11** | MySQL 事务秒杀（`SeckillInventoryIT` 11/11）、SHA-256 流量门槛 A/B、领券防重 | A/B 转化依赖后续真实流量归因 |
| `geek-aftersale-service` | Surefire **14/14** + Failsafe **1/1** | 仓审归属与超量拦截、`V3` 退款台账与并发锁、折让原因强制、`AftersaleMigrationIT` | 换货/维修与第三方退货承运商不在闭环内 |
| `geek-service-center` | Surefire **5/5** | 坐席原子容量与 `QUEUED` 排队、SLA 违约追踪、订单/售后联动联查 | `ChatWebSocketHandler` (`/ws/service/**`) 握手/帧级 JWT 鉴权为已登记域外待治理项 |
| `geek-settlement` | Surefire **8/8** + Failsafe **1/1** | `V3` 退款幂等扣减、`V4` `LIVE`/`SEED` 隔离、停止昨日结转、`SettlementMigrationIT` | `AI_CONVERT_RATE` 仅 `SEED` 基线，无实时埋点；无独立 CSV 导出接口 |
| `geek-ai` | Surefire **56/56** + Failsafe **18/18** | `FieldEvidenceGrounder`、实时 SKU 报价路由、Token/成本护栏、v2 (FPR `0/12`) & v3 TEST (FPR `0/16`, E2E `30/32`) | 离线本地 `BM25 + 字段门禁`（`$0.00` / `0` 远程 LLM）；Milvus 为配置骨架；Ollama 本机未部署 |

### 3.2 前端 4 应用与 6 共享包（Vue 3 / TS / Vite 5 / pnpm 11.8.0）

| 范围 | 组件 | 验证结果 | 备注 / 边界 |
|---|---|---|---|
| **4 前端应用** | `mall-web` (`:8088`) | `typecheck` + `build` + Vitest **29/29** + Playwright `test:browser` | 零 `<el-*>` 残留；`OrderDetailView.vue` 存 1 处 `演示环境` 提示文案 |
| | `admin-web` (`:8089`) | `typecheck` + `build` + Vitest **21/21** + Playwright `test:browser` | 入口 JS `20.15 kB`；全局 `ElementPlus` 仍预加载 `vendor-element-plus` (`786.89 kB`) |
| | `mobile-uniapp` (`:8090`) | `typecheck` + `build:h5` + `build:mp-weixin` + Vitest **6/6** + Playwright `test:browser` | 仅 Chromium `375x812` 模拟视口验证，未做移动/小程序真机测试 |
| | `ops-screen` (`:8091`) | `typecheck` + `build` + Vitest **4/4** + Playwright `test:browser` | 入口 JS `20.57 kB`；`Promise.allSettled` 单源独立降级 |
| **6 共享包** | `design-tokens`、`shared-icons`、`business-enums`、`api-types`、`api-client`、`shared-utils` | 随工作区 `pnpm --dir frontend typecheck` / `test` / `build` 全量验证通过 | 统一 `PICKING` vs `STOCKOUT_BLOCKED`、金额格式化与状态符号 |

### 3.3 数据库、契约、观测与端到端套件

| 类别 | 验证项与结果 | 复测入口 |
|---|---|---|
| **11 个业务库** | `AllServiceMigrationsIT` 全新 11 库迁移 + 升级路径通过；`db-consistency-check.ps1` 实库 **16/16 PASS**（坏库 6/16 准确报 FAIL）；`mysql-least-privilege-drill.ps1` **97/97 PASS** | `scripts/db-consistency-check.ps1`、`scripts/mysql-least-privilege-drill.ps1` |
| **契约与配置** | `event-contract-check.py` **11/11 PASS**；5 套 Compose（base/dev/debug/test/observability）校验通过；`scan-public-secrets.py` PASS；`test_trivy_regression_gate.py` **2/2 PASS** | `scripts/contract-check.ps1`、`scripts/scan-public-secrets.py` |
| **观测与故障恢复** | `promtool test rules recovery-alerts.test.yml` **SUCCESS**；`service-recovery-check.py` 7 进程 3/3 故障演练 PASS（139.48s，0 重复副作用） | `python scripts/service-recovery-check.py` |
| **E2E 套件** | Playwright 全部 **12/12 PASS**：`test:api` **2/2** + `test:browser` **9/9**（`mall-web` 3、`admin-web` 2、`mobile-uniapp` 3、`ops-screen` 1）+ Batch 11 跨店主场景 `test:master` **1/1**（45.5s，含单源 500 故障降级与自愈） | `pnpm --dir e2e test:api`、`test:browser`、`test:master` |

---

## 4. 能力分级与复测入口（Capability Tiers）

| 分级 | 能力清单 | 复测命令 / 入口 |
|---|---|---|
| **已实现 / Implemented** | - 购物车与 `BUY_NOW` 直买报价、乱序防错与幂等模拟支付<br>- 跨店多仓 `(merchantId, warehouseId)` 履约、部分发货与仓审退货归属校验<br>- 原生售后视图、按分守恒部分退款、结算幂等冲抵与 `LIVE`/`SEED` 指标隔离<br>- ES ID 对账与别名原子切换、MySQL 事务秒杀、A/B 流量门槛分流、客服原子容量与 SLA<br>- 管理端 `HttpOnly` Cookie + CSRF 会话、刷新轮换/撤销、网关阻断 `/internal/`、11 库最小权限脚本<br>- 商家子单万级稳定分页（`maxSqlPerPage=3`）、53 位 JS 安全 `DistributedId`、7 进程故障恢复与 4 端 Chromium E2E | `mvn -B -ntp -f backend/pom.xml -Pintegration verify`<br>`pnpm --dir frontend typecheck && pnpm --dir frontend test && pnpm --dir frontend build`<br>`powershell -File scripts\db-consistency-check.ps1`<br>`$env:E2E_BASE_URL='http://127.0.0.1:8088'; pnpm --dir e2e test:api; pnpm --dir e2e test:browser; pnpm --dir e2e test:master`<br>`python scripts\service-recovery-check.py` |
| **实验性 / Experimental** | - **AI 离线/本地检索接地 (`BM25 + FieldEvidenceGrounder`)**：原 12 题与新增 16 题留出集 FPR 均为 `0.00%`，但未在独立部署的真实 Embedding（`bge-m3`）或在线付费大模型上做大规模 SLA 评测<br>- **微信小程序构建产物 (`build:mp-weixin`)**：已通过编译构建，未经真机与微信开发者工具联调<br>- **单机 JMeter 冒烟与分页压测**：仅用于同机回归基线，非生产容量结论 | `mvn -B -ntp -f backend/pom.xml -pl geek-ai -Pintegration verify`<br>`pnpm --dir frontend --filter @geek-mall/mobile-uniapp build:mp-weixin`<br>`powershell -File scripts\perf-run.ps1` |
| **需人工处理 / Manual** | - 触发 `TradeRecoveryManualAttention`（`MANUAL`）或 `TradeLateReturnPending` 时的渠道流水人工对账（只读视图 `trade_historical_refund_reconciliation`）<br>- `DomainEventDeadLetters` 白名单分批重放（单批 ≤ 100 条，`SYSTEM_ADMIN` 操作）<br>- 历史已发货/已结算跨店错单处理与 11 库最小权限分阶段切换（阶段 A→D 回收 `geek` 超权）<br>- 不可逆 Schema 升级（Trade V8/V9、Inventory V7、AI V7–V9）后须向前修复发布，禁止直接回退旧二进制 | 参见 [`docs/recovery-rollout.md`](recovery-rollout.md) 与 [`docs/security-access-matrix.md`](security-access-matrix.md)<br>`pwsh -File scripts/mysql-least-privilege-drill.ps1` |
| **另行立项 / Future Project** | - 真实微信/支付宝扣款、真实渠道退款到账与税控电子发票<br>- 真实仓储 WMS、第三方退货物流承运商对接<br>- 生产级大版本框架跃迁（Spring Framework `6.1 → 7.0` / Spring Security `6.3 → 6.5` / Tomcat `10.1.31 → 10.1.58` 全车队升级）、MinIO 长期替代选型、公网 TLS/WAF<br>- 生产级多活容灾、异地备份 RPO/RTO 与大规模 Milvus 集群向量检索 | 需独立业务授权、架构评审与安全准入 |

---

## 5. 第二轮全面升级验收增量（Round 2：Wave 0–4 双模型协作交付）

> **协作模式**：总调度与主审查官 **Gemini 4 Neon (High)** + 本机 Codex CLI **`gpt-6.2-sol`（`high` 负责深审/辩论/高难施工/交叉终审，`medium` 负责中低难模块）**；基线里程碑 `5b18eec` → 底座 `3703eb0` → Wave 1（7 路 `--worktree` 零重叠合入）→ Wave 2–4 全链路实机验证。

### 5.1 第二轮核心交付能力（Directions A–E）

| 方向 | 第二轮落地内容 | 实测硬证据 |
|---|---|---|
| **A. 安全与工程债务清零** | - **WebSocket 聊天全链路鉴权**：Nginx `location = /ws/service/chat` → Gateway `ServiceChatWebSocket`（上游确认后升级、脱敏日志零泄露 `ticket`）→ Service-Center 单次票据 `ChatTickets` + Redis 扇出 `ChatFanout`<br>- **客服订单/售后全联查补全**：`AftersaleInternalController` `/api/v1/internal/aftersales/lookup` + `TradeOrderSupportController` `/support`，彻底消除 `UNAVAILABLE:HTTP_401`<br>- **Checkout 事务解耦（D2）**：依赖 HTTP 调用与序列化移出事务，持有连接期间 `0` 外部调用；统一 `InternalServiceAccess.verifier` 恒定时间密钥比对<br>- **`admin-web` 按需减包**：冷登录 `/login` JS+CSS 经 Brotli 压缩降至 **`57.8 kB`**（较 `786 kB` 基线 **`-92.6%`**） | `geek-gateway` 17/17、`geek-service-center` 20/20、`geek-trade` 39/39；实机 Nginx→Gateway→Service-Center 握手 `101` + REST 经 Redis 扇出推送 + 票据重放 `401` + 网关日志 `0` 泄露；客服联查实测 `tradeLookupStatus=FOUND` + `aftersaleLookupStatus=FOUND` |
| **B. 实时埋点与高阶业务闭环** | - **A/B 渲染曝光 & AI 对话 `LIVE` 转化漏斗**：签名 `exposureToken`、前端 1 秒可见曝光回传、`ANALYTICS_ACTOR_SECRET` 统一匿名化 HMAC、`BehavioralEventConsumer` 72h 归因窗口实时投影<br>- **换货/维修与分单开票闭环**：`geek-inventory-fulfillment` `V8` 独立换货预占、`geek-aftersale-service` `V4` 质检/维修/发货/买家确认与 7 天自动收口、`geek-trade` `V10` + `geek-settlement` `V5` 分单开票认领与退款冲红事件 `trade.invoice.adjustment-required.v1`<br>- **版本化结算对账单导出**：CSV（防公式注入）与 JSON（`schemaVersion=1`）导出 + 历史不明流水 `REVIEW_REQUIRED` 隔离 | 实机 `HOME_HERO` 曝光 → `/admin/analytics/conversion` 返回 `dataSource="LIVE"`；结算单导出 CSV/JSON 均 `200`；`event-contract-check.py` **15/15 PASS** |
| **C. AI 导购与搜索进阶** | - 事务化 AI 对话归因事件 `ai.turn.completed.v1` + 集中预算代理 `ModelBudgetProxy`（`APPLICATION` / `DETERMINISTIC` / `REMOTE_EVAL`）<br>- 搜索可选个性化 `PersonalizedSearch`（`V3`、一键清除偏好）；`docker-compose.ai-local.yml` 隔离本地 Ollama 向量候选链路<br>- 修复 `TurnCancellation` / `ModelBudgetProxy` OkHttp 线程安全 `call.cancel()` 与 `OrchestratorService` 提交后发送 `message.complete` 时序竞态 | `geek-ai` Surefire **62/62** + `MultiTurnEvaluationTest` 24 脚本 **65/65** + `AgentExecutionIT` **11/11** + `KnowledgeRetrievalIT` **4/4**；限额远程 DeepSeek Flash 实模型策略校验 **4/4 PASS**（预留实耗 **`$0.017`** `<= $0.05`） |
| **D. 四端 UI/UX 精品重构** | - 保留全部 Round 1 路由与交互契约，升级 `mall-web` / `admin-web` / `mobile-uniapp` / `ops-screen` 视觉层次、焦点可见、减弱动效（`prefers-reduced-motion`）、H5 `375px` 与大屏 `1920px` 零溢出适配 | 4 端 `typecheck` PASS、Vitest **62/62**、4 端 `build` + `build:mp-weixin` PASS；Playwright 全量 **23/23 PASS**（Round 1 `12` + Round 2 `11`） |
| **E. 可观测性、镜像加固与 11 库最小权限落地** | - **全栈观测（Wave 2）**：OTel Collector（修复 v0.121.0 `max_interval`）+ Tempo + Prometheus + Grafana + Blackbox + MySQL Exporter，构建 `geekmall-observability-agent:2.16.0`<br>- **基础镜像与依赖加固（Wave 3）**：前端切换 `nginx:1.29-alpine` + `apk upgrade`，后端切换 `mcr.microsoft.com/openjdk/jdk:21-ubuntu` 并升级 `netty-bom:4.1.137.Final` + `bcprov-jdk18on:1.85`<br>- **11 库最小权限真实切换（Wave 4）**：在运行库完成 Stage 1（22 个 `geek_app_*`/`geek_mig_*` + `geek_audit_ro` + `geek_obs_exporter`）→ 11 长驻容器剥离全部 `geek_mig_*` 迁移凭据（仅持 `geek_app_*` DML 凭据并设 `SPRING_FLYWAY_ENABLED=false`）→ Stage 2 彻底回收 `'geek'@'%'` 超权 | Prometheus **31/31 targets UP**、`observability/verify.py scrapes` & `redaction` 双 PASS；7 进程故障恢复 **3/3 PASS**；Trivy 0.76.2 前后端代表镜像全部达成 **OS `0 CRIT / 0 HIGH`**（前端总计 **`0/0`**，`gateway` 依赖从 `4C/40H` → **`1C/19H`**）；隔离演练 **97/97 PASS** + 运行库 `'geek'@'%'` 实测 `ERROR 1044`、`geek_app_trade` 跨库/DDL `ERROR 1142`、11 容器 `0` 迁移凭据泄露、`db-consistency-check.ps1` **16/16 PASS** |

### 5.2 第二轮全量门禁汇总（Round 1 → Round 2 对比）

| 验收项 | Round 1 基线 | Round 2 实测结果 | 增量 / 状态 |
|---|---:|---:|---|
| 后端 13 模块 Surefire 单测 | 177/177 | **283/283** | **+106 PASS** |
| 后端 Failsafe 集成测试（MySQL 8.4 + ES + MQ） | 54/54 | **54/54**（含 9 份新 Flyway 迁移全绿） | **PASS** |
| 前端 4 应用 Vitest 单测 | 60/60 | **62/62** | **+2 PASS** |
| Playwright E2E（全 6 项目，Google Chrome） | 12/12 | **23/23**（超权回收后复验全绿） | **+11 PASS** |
| 事件契约校验 `event-contract-check.py` | 11/11 | **15/15** | **+4 PASS** |
| 11 库数据一致性 `db-consistency-check.ps1` | 16/16 | **16/16**（只读 `geek_audit_ro` 执行） | **PASS** |
| 11 库最小权限演练 & 实库超权回收 | 仅隔离演练 97/97 | **隔离 97/97 + 运行库真实回收 + 0 迁移凭据常驻** | **LIVE VERIFIED** |
| Trivy 0.76.2 安全镜像扫描 | 前端 80 OS / 后端 3 OS + 4C/40H (`gateway`) | **全栈 OS 0/0；前端总计 0/0；`gateway` 1C/19H** | **-100% OS / -75% GW CRIT** |
| 双模型交叉审查（Neon High ↔ `gpt-6.2-sol high`） | — | **0 P0 / 1 P1 已现场清零（剥离容器 Flyway 迁移凭据）** | **SIGNED OFF** |
