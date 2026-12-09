# Geek Mall 经营与结算指标字典（Metrics Dictionary）

> **单一事实来源（Single Source of Truth）**：本文档统一财务结算、运营后台（`admin-web`）、商家看板与运营大屏（`ops-screen`）的指标口径、数据源、归因规则、时区与异常语义。财务指标可从结算明细重算，行为转化率可从独立的行为事件投影重算。

---

## 1. 全局口径约定

| 项目 | 约定 |
|---|---|
| **业务时区** | 财务自然日使用 `Asia/Shanghai`（UTC+8），MySQL 连接使用 `serverTimezone=Asia/Shanghai`。行为事件时间、转化队列日期与迟到截止时间使用 UTC。 |
| **权威数据源** | 订单结算明细：`geek_settlement.settlement_pending_item`；退款流水明细：`geek_settlement.settlement_refund_application`；日维度事实汇总：`geek_settlement.analytics_metric_daily`；结算单与余额：`settlement_statement` / `settlement_statement_item` / `withdrawal_request`。 |
| **数据来源隔离 (`data_source`)** | `LIVE`（运行时真实交易/测试产生的结算与退款记录）与 `SEED`（`R__phase5_settlement_seed.sql` 演示基线数据）严格分离。平台与商家实时看板默认仅聚合 `data_source = 'LIVE'`，绝不将演示种子混入实时事实。 |
| **更新频率** | 后端指标随 `/api/v1/internal/settlement/order-completed` 与 `/api/v1/internal/settlement/refund` 事件事务实时重算写入 `analytics_metric_daily`；每日 `00:05 (Asia/Shanghai)` 由 `AnalyticsDailyCarryJob` 执行跨日检查（不复制昨日数值到今日）；`ops-screen` 每 `10s` 轮询刷新。 |

---

## 2. 核心指标定义与重算公式

### 2.1 `ORDER_COUNT`（支付订单数）

- **业务定义**：进入结算口径的已支付且完成履约的平台订单数（或当前商家视角下涉及该商家的订单数）。
- **统计口径**：按 **订单号 `order_no` 去重**，而非按商品明细行或履约包裹数累加。
- **单位**：`单`（整数，`>= 0`）。
- **数据源与重算 SQL**：
  ```sql
  -- 平台当日（metric_date = :bizDate, LIVE）
  SELECT COUNT(DISTINCT order_no)
  FROM settlement_pending_item
  WHERE data_source = 'LIVE' AND metric_date = :bizDate;

  -- 单商家当日（merchant_id = :merchantId, LIVE）
  SELECT COUNT(DISTINCT order_no)
  FROM settlement_pending_item
  WHERE data_source = 'LIVE' AND merchant_id = :merchantId AND metric_date = :bizDate;
  ```
- **边界约束**：同一订单包含多条 SKU 明细或被重复投递同一 `order_item_id` 时，`ORDER_COUNT` 只计 `1` 次；仅当出现新的不同 `order_no` 时才递增。

### 2.2 `SETTLEMENT_LINE_COUNT`（结算明细行数）

- **业务定义**：进入结算流水的订单商品明细行数量（用于和 `ORDER_COUNT` 区分“按单”与“按行”）。
- **统计口径**：按 **订单明细行 `order_item_id` 去重**（`settlement_pending_item` 主业务键 `uk_pending_item(order_item_id)`）。
- **单位**：`行`（整数，`>= 0`）。
- **重算 SQL**：
  ```sql
  SELECT COUNT(DISTINCT order_item_id)
  FROM settlement_pending_item
  WHERE data_source = 'LIVE' AND metric_date = :bizDate;
  ```
- **不变式**：同一作用域与时间窗内，当 `ORDER_COUNT > 0` 时恒有 `SETTLEMENT_LINE_COUNT >= ORDER_COUNT`。

### 2.3 `PAID_USERS`（支付用户数（去重））

- **业务定义**：同一作用域与时间窗内产生上述支付结算订单的去重买家账号数。
- **命名约束**：前端与大屏**必须**命名为 **“支付用户数（去重）”**，严禁误标为“当前活跃用户”（该口径不统计浏览/登录活跃，仅统计有支付结算成交的买家）。
- **统计口径**：按 **买家 `user_id` 去重**（`COUNT(DISTINCT user_id)`，SQL 自动忽略 `user_id IS NULL` 的未归因历史/兼容记录）。
- **单位**：`人`（整数，`>= 0`）。
- **重算 SQL**：
  ```sql
  SELECT COUNT(DISTINCT user_id)
  FROM settlement_pending_item
  WHERE data_source = 'LIVE' AND metric_date = :bizDate AND user_id IS NOT NULL;
  ```
- **不变式与兼容说明**：
  - 同一作用域与时间窗内**恒满足** `PAID_USERS <= ORDER_COUNT`（一个用户可下多笔订单，一笔订单仅归属一个买家）。
  - 若上游内部调用方（如旧版 `TradeRecoveryJobs -> SettlementClient.orderCompleted`）未传递 `userId`，系统绝不以订单数或随机数伪造 `PAID_USERS`，而是仅对已归因记录去重计数，并在响应元数据中显式返回 `unattributedOrderCount`（未携带 `userId` 的订单数）供对账排查。

### 2.4 `GMV`（实时成交额 / 结算收入基数）

- **业务定义**：进入结算明细的实付商品行金额汇总（扣除优惠分摊后的订单行应付金额 `income`）。
- **统计口径**：`SUM(income)`。
- **单位**：`元`（CNY，保留 2 位小数，`>= 0.00`）。
- **重算 SQL**：
  ```sql
  SELECT COALESCE(SUM(income), 0.00)
  FROM settlement_pending_item
  WHERE data_source = 'LIVE' AND metric_date = :bizDate;
  ```
- **可加性**：在平台与各商家之间**完全可加**（`平台 GMV = 各商家 GMV 之和`）。

### 2.5 `REFUND_AMOUNT`（退款金额；商家看板兼容字段 `REFUND`）

- **业务定义**：指定日期内实际受理并记入结算退款流水的退款总额（含部分退款与整行退款）。
- **日期归因规则**：归因到 **退款流水发生/记账日**（`settlement_refund_application.metric_date`，即 `Asia/Shanghai` 下退款记录 `created_at` 所在自然日），**不回溯修改原订单下单日的 `GMV` 或 `ORDER_COUNT`**。
- **店铺/商家归因规则**：通过 `settlement_refund_application.order_item_id = settlement_pending_item.order_item_id` 关联到原商品行的 `merchant_id`。若极少数极端场景下退款先于 `order-completed` 到达（`RECORDED` 状态且暂无 `pending_item`），平台当日 `REFUND_AMOUNT` 仍计入，待 `order-completed` 补齐后自动完成商家归因与行内 `refund_amount` 封顶扣减。
- **单位**：`元`（CNY，保留 2 位小数，`>= 0.00`）。
- **重算 SQL**：
  ```sql
  -- 平台当日退款总额（LIVE）
  SELECT COALESCE(SUM(amount), 0.00)
  FROM settlement_refund_application
  WHERE data_source = 'LIVE' AND metric_date = :bizDate;

  -- 单商家当日退款总额（LIVE）
  SELECT COALESCE(SUM(ra.amount), 0.00)
  FROM settlement_refund_application ra
  JOIN settlement_pending_item p ON p.order_item_id = ra.order_item_id
  WHERE ra.data_source = 'LIVE' AND p.data_source = 'LIVE'
    AND p.merchant_id = :merchantId AND ra.metric_date = :bizDate;
  ```

### 2.6 `PAYABLE_AMOUNT`（商家净结算应付款）

- **业务定义**：商家在扣除平台佣金、已生效退款并计入调账后的净应得款项。
- **计算公式**：`PAYABLE_AMOUNT = income - commission - refund + adjustment`（由 `SettlementCalculator.payable` 统一计算，保留 2 位小数）。
- **单位**：`元`（CNY）。
- **重算来源**：
  - 实时明细口径：`COALESCE(SUM(income - commission - refund_amount), 0.00)`（来自 `settlement_pending_item`）。
  - 账单可提现口径：已确认结算单 `SUM(payable)` 减去占用中提现申请 `SUM(amount)`（`status IN ('PENDING','APPROVED','PAID')`）。当发生**先提现后退款**时，`netBalance` 允许为负（表示商家欠款冲抵），`availableBalance = max(0, netBalance)`；因 `analytics_metric_daily` 要求非负，`PAYABLE_AMOUNT` 在查询接口实时计算返回，不向 `analytics_metric_daily` 写入负值。

### 2.7 行为转化率

| 指标 | 分母 | 分子 |
|---|---|---|
| `AI_CONVERT_RATE` | UTC 队列日期内至少完成一次有效购物对话、且该次对话带分析会话的去重登录账号。 | 同账号同会话的订单通过实际使用的结算预览关联到该次对话，满足 `turn ≤ preview ≤ payment < turn + 24h`。按 `orderNo` 去重，同一账号在同日只贡献一次转化。 |
| `AB_PAID_CONVERT_RATE` | 每个实验中每个登录账号按 UTC 事件时间选第一条有效渲染曝光，归入该条曝光的变体和日期。 | 同账号同会话的订单通过实际使用的预览关联到该条曝光，满足 `exposure ≤ preview ≤ payment < exposure + 7d`。每个账号在每个实验中只贡献一次转化。 |

- 投影输入为 `ai.turn.completed.v1`、`marketing.ab.exposed.v1`、`trade.checkout.previewed.v1` 和 `payment.payment.succeeded.v1`。`behavioral_event_receipt` 记录消费事件 ID，`behavioral_ai_turn`、`behavioral_ab_exposure`、`behavioral_checkout_preview` 和 `behavioral_payment` 分别按对话、曝光及分组、预览和订单及支付业务键去重。无归因历史支付、跨账号/会话或会话为空的事件不参与支付关联。未完成关联的乱序事件可在后续查询时补齐。
- 截止时间为队列日期结束后的归因窗口（1 天或 7 天）加 72 小时。到达时间等于或晚于截止时间的事实保留在投影中供审计，不改变已成熟队列。退款使用财务退款口径，支付转化按首笔成功支付计算。
- `GET /api/v1/admin/analytics/conversion?from=YYYY-MM-DD&to=YYYY-MM-DD[&experimentCode=…]` 供 `SYSTEM_ADMIN` 和 `OPS` 查询，首尾日期均计入，最多 31 天。返回 UTC `asOf`、`dataSource` 和 `rows`。指定实验时仅返回该实验的转化。没有符合条件的队列时返回 `EMPTY`，分母为零时 `rate` 为 `null`，成熟前 `provisional` 为 `true`。
- `diagnostics` 按曝光日期、实验和变体返回 `guestExposureCount` 与 `renderedAssignmentCount`。`assignments` 从 Marketing 查询按分组日期统计的实际分组数，含未渲染分组，单独返回 `LIVE`、`EMPTY` 或 `UNAVAILABLE`。访客登录后使用新的账号与会话归因，访客曝光不计入登录队列。
- 行为投影与财务表独立。模拟器中真实执行的操作属于 `LIVE`，历史大屏 `AI_CONVERT_RATE=0.1240` 属于 `SEED`。部署通过 `ANALYTICS_ACTOR_KEY` 为行为生产者配置共享的专用归因密钥，Marketing 可通过 `MARKETING_AB_SIGNING_KEY` 单独配置凭证签名密钥。

---

## 3. 跨日结转、迟到事件与幂等规则

1. **禁止“昨日结转冒充今日事实”**：
   - `AnalyticsDailyCarryJob`（每日 `00:05 Asia/Shanghai`）**禁止**把昨日的 `ORDER_COUNT` / `GMV` / `PAID_USERS` 复制写入今日的 `analytics_metric_daily`。
   - 当今日尚无任何 `LIVE` 结算或退款事件时：
     - 今日实际值均为 `0`（`carryForward = false`）。
     - 接口通过独立的参考字段暴露最近历史基准：`referenceDate`（如 `2026-12-07`）与 `referenceOverview`（如 `{ ORDER_COUNT: 7 }`），前端必须将其区分为“昨日参考/历史对照”，而不是“今日实时达成”。
2. **迟到事件与跨日处理**：
   - **跨日完成结算**：D-1 日创建并支付的订单若在 D 日才完成履约并触发 `order-completed`，默认记入 D 日结算事实（`metric_date = D`），确保已关闭的 D-1 日报表不被静默改写；同时支持幂等重放。
   - **跨日退款**：D 日订单在 D+k 日发生退款时，`REFUND_AMOUNT` 归因到 D+k 日的 `metric_date`，同时累加更新原 `settlement_pending_item.refund_amount`（上限不超过 `income`）及已出账 `settlement_statement`。
   - **重复投递幂等**：
     - `order-completed` 按 `order_item_id` 幂等：同一行重放返回 `IDEMPOTENT`，绝不重复累加 `ORDER_COUNT`、`SETTLEMENT_LINE_COUNT`、`PAID_USERS` 或 `GMV`。
     - `refund` 按 `refund_no` 及 `(aftersale_no, order_item_id)` 双重幂等：重试返回 `IDEMPOTENT`，绝不重复记账 `REFUND_AMOUNT` 或重复扣减商家余额。

---

## 4. 跨店订单：为什么平台订单数（`1`）不等于各店订单数之和（`2`）

以一笔真实跨店订单 **`GM202612080001`** 为例：
- 买家 `userId = 6001` 在同一次结算中下单，包含 2 条明细行：
  - 明细行 A（`orderItemId = 200101`）：商家 `2001`，实付 `income = 120.00` 元
  - 明细行 B（`orderItemId = 200201`）：商家 `2002`，实付 `income = 80.00` 元

各视角聚合结果如下：

| 指标 | 平台视角（全平台汇总） | 商家 2001 视角 | 商家 2002 视角 | 各店直接相加 | 是否可加 | 说明 |
|---|---:|---:|---:|---:|---|---|
| `ORDER_COUNT` | **1** | 1 | 1 | **2** | 否 | 平台按全库 `DISTINCT order_no` 去重为 1 单；两家店铺各自都参与了这 1 笔订单的履约，在各自店铺看板上各算 1 单，因此各店之和（2）> 平台实单数（1）。 |
| `SETTLEMENT_LINE_COUNT` | **2** | 1 | 1 | **2** | 是 | 每条 `order_item_id` 只归属唯一商家，全平台与各店之和恒等。 |
| `PAID_USERS` | **1** | 1 | 1 | **2** | 否 | 同一买家 `6001` 在两店均有消费，全平台去重仍为 1 人，满足 `PAID_USERS (1) <= ORDER_COUNT (1)`。 |
| `GMV` | **200.00** | 120.00 | 80.00 | **200.00** | 是 | 各明细行实付金额互斥归属对应商家，平台等于各店之和。 |

---

## 5. `R__phase5_settlement_seed.sql` 评估与 `SEED` / `LIVE` 隔离说明

### 5.1 历史种子现状评估
经核查 `backend/geek-settlement/src/main/resources/db/migration/R__phase5_settlement_seed.sql`，该脚本包含两类演示数据：
1. **基础运行规则与保证金**：佣金规则 `id=92001`（默认 5% 费率）、商家保证金 `merchant_id=2001/2002`。这两项属于系统运行前置配置，必须保留。
2. **演示统计快照与演示流水**：
   - `analytics_metric_daily` 中 8 条按 `CURDATE()` 生成的演示行（主键 `TO_DAYS(CURDATE())*100 + 1..8`）：`GMV=2836420.00`、`ORDER_COUNT=8492`、`PAID_USERS=26104`、`AI_CONVERT_RATE=0.1240` 及 4 个品类演示值。
   - `settlement_pending_item` 中 5 条固定主键演示流水（`id` `93001..93005`，总额 `15,095.00`）。
   - **发现的问题**：
     1. 8 条 `analytics_metric_daily` 演示数值（`8492` 单 / `283.6 万`）无法从 5 条 `settlement_pending_item` 明细重算得出；
     2. 其中 `PAID_USERS (26,104) > ORDER_COUNT (8,492)` 违背去重支付人数恒小于等于订单数的业务不变式；
     3. 旧逻辑在当日直接用 `CURDATE()` 累加 `analytics_metric_daily`，导致真实运行订单（+1）会直接叠加上种子值 `8492` 变成 `8493`。

### 5.2 隔离方案与影响范围
为避免静默篡改历史脚本或破坏已有环境校验（如 `scripts/stage4-verify.ps1` 对 `WHERE NOT EXISTS` 的检查与 `scripts/db-consistency-check.ps1` 对 `analytics_metric_daily` 非空非负的检查），本批次采取以下**可审计的增量隔离方案**：
1. 新增迁移 `V4__metrics_fact_and_attribution.sql`：
   - 为 `settlement_pending_item`、`settlement_refund_application`、`analytics_metric_daily` 增加 `data_source VARCHAR(16) NOT NULL DEFAULT 'LIVE'`（及业务日 `metric_date`、`user_id` 字段），并将 `analytics_metric_daily` 唯一键扩展为 `uk_metric(metric_date, metric_code, dimension, data_source)`。
   - 在已升级的存量库中，将既有演示流水（`id IN (93001..93005)`）及既有种子日指标（`id = TO_DAYS(metric_date)*100 + (id % 100)` 且 `id % 100 BETWEEN 1 AND 8`）显式标记为 `data_source = 'SEED'`，不删除历史记录。
2. 在 `R__phase5_settlement_seed.sql` 中保留全部 `WHERE NOT EXISTS` 幂等写法与原演示数值不变，仅补全 `data_source = 'SEED'`（以及 `93001..93005` 的 `metric_date`），保证全新空库执行 `V1..V4 + R__` 后，演示数据也不会落入 `LIVE` 空间或与 `LIVE` 唯一键冲突。
3. 在 `SettlementController` 中：
   - 实时盘面与时间序列默认只读写 `data_source = 'LIVE'`，任何指标均从 `settlement_pending_item` 与 `settlement_refund_application` 重算生成；
   - `SEED` 基线仅作为独立的 `seedOverview` / 参考元数据暴露（并明确标注 `SEED` 不可作为真实营收），不再与 `LIVE` 累加混算。

---

## 6. 运营大屏（`ops-screen`）健康与异常处理规范

| 数据源 | 接口 | 状态语义与降级规则 |
|---|---|---|
| **经营指标与趋势** | `GET /api/v1/admin/analytics/dashboard`<br>`GET /api/v1/admin/analytics/metrics` | 展示时间窗（`当日 (Asia/Shanghai)` / `近 N 天`）、单位（`元` / `单` / `人` / `行`）、数据来源标签（`实时明细聚合 · LIVE` / `今日暂无成交` / `参考昨日`）与 `updatedAt`。接口异常时保持离线告警态，不伪造成功时间。 |
| **热销品库存风险** | `GET /api/v1/admin/inventory/low-stock-summary` | 使用 `Promise.allSettled` 与客服 SLA **独立加载**。单源失败时显示 **`未知 / 依赖中断`** 与 **`最后成功时间`**（或“暂无成功记录”），**严禁置零后标记已加载**；恢复成功后自动清除错误态并更新数值与最后成功时间。 |
| **客服响应 SLA 风险** | `GET /api/v1/admin/service/sla-breach-summary` | 同上，与库存风险互不影响：当库存风险接口中断时，客服 SLA 仍正常刷新并更新其自身的最后成功时间戳。 |
| **退款风险指标** | 来自 `overview.REFUND_AMOUNT` / 趋势聚合 | 展示退款总额（`元`）与占当日 GMV 比例（GMV=0 时显示 `0.0%` 或不适用，不除零），严格区分“无退款（0）”与“数据加载失败”。 |
