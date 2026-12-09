# 恢复能力迁移与运行

本轮在隔离环境验证迁移和故障恢复，没有对用户业务库执行迁移或部署。支付仍使用模拟通道。部署多实例、接入真实支付渠道、私有知识库 ACL 不在本轮范围。

MinIO Docker Hub 镜像在干净 GitHub runner 上已无法拉取。本机此前缓存的实际分发为 coollabsio 的 GHCR 镜像，已检查远程 manifest 并固定同一摘要 `sha256:a4938f37f1be1841b8e7b627ad0207b265345fd0d063e42d7410c78af0e63e68`，Compose 与解析集成测试均直接引用真实仓库，没有新增本地 retag 映射。它是原 RELEASE.2025-04-22T22-12-26Z 的分发，不是平台升级或安全清零；[MinIO 上游仓库](https://github.com/minio/minio) 已归档且改为源码分发，长期平台替换/升级仍需独立处理。

## 迁移顺序

先停止旧 Trade 和 AI 实例及其工作器，再迁移并启动新版本；这不是支持新旧二进制混跑的滚动升级。支付入口停机期间由支付渠道保留并重试通知，恢复后核对支付单和渠道流水。

1. Inventory 使用携带 orderId 的释放入口，为取消订单写入关闭记录。
2. Marketing V5、Member V3 建立订单级关闭标记，并从既有资产预留状态回填。启动新版本以拒绝关闭后到达的冻结。
3. Trade V8 将迟到支付按 paymentNo 建立返还记录和任务，旧订单级任务退役。历史异常流水缺失或非模拟渠道进入人工处理；不自动修改历史成功退款。取消订单的库存和资产释放任务会重新执行一次，以补齐关闭标记。V9 增加用户范围的加购步骤键。
4. AI V7 建立 Turn、计划和步骤检查点；V8 将已有 READY 文档的最新版本保留为 ACTIVE，其余版本退役，首次轮询建立索引代次。V9 增加真实 ES index_uuid；旧 NULL 身份在首次轮询时触发一次受控重建。

启动后核对 Flyway 校验结果、过期 RUNNING 任务、MANUAL 状态、迟到返还和最老积压。历史成功退款通过只读 `trade_historical_refund_reconciliation` 视图供运营与渠道核实，不能仅依据本地 SUCCESS 自动修账。

旧 Trade 将 PAYMENT_AFTER_CLOSE 的 business_no 理解为订单号，新版本理解为支付单号；旧 AI 不识别候选激活状态。迁移后不能直接回退到旧二进制。需要修复后向前发布；知识文档版本回退使用新版本的管理员激活接口。

## RabbitMQ 隔离与重放

新版本不修改既有业务队列的声明参数，保留已入队消息。监听器有限重试后使用 mandatory 和 publisher confirm 发布至持久 DLQ，确认失败则保留原消息重试。部署时可执行 `scripts/rabbit-recovery-policies.py --container <broker>`，安装仅匹配三条关键队列的死信策略。

SYSTEM_ADMIN 可通过 Trade/Inventory 的 dead-letters 管理接口重放白名单事件类型；每批最多 100 条。事件 ID 保持不变，确认原队列收到后才确认 DLQ 消息。非法事件留在 DLQ，需修复内容后处理。重放审计记录用户、队列、数量和请求 ID；消费者数据库去重仍是最终幂等保障。

Prometheus 恢复告警已添加规则用例。缺少 Broker/数据库观测时指标返回 NaN，不伪装成积压为零。

## Agent 和知识库

调用者必须为同一意图重试保留 requestId。未传键的旧接口会生成新键，不提供跨请求的重试保证。已准备的失败 Turn 使用原键恢复，或显式放弃后发起新意图。取消保留已提交业务步骤，不能撤销已经完成的加购。

加购事务只保存步骤标记和数量写入，远程商品/库存读取位于事务外。完整响应生成失败时，已提交标记阻止再次加购，重试继续生成并持久化响应。并发返回使用同一份已保存结果。

知识候选全部分块完成索引后才激活，失败期间旧 ACTIVE 版本继续使用。显式下架由 SQL 立即拦截。SQL 成功标记绑定物理 ES UUID，每轮写入后也核对身份；删除或同名自动重建会使全部旧标记失效，再从 SQL 重建映射和分块。`KNOWLEDGE_INDEX` 必须是 AI 独占的物理派生索引，不能指向共享索引或别名；身份变化时程序可能删除并重新创建此派生索引。Compose 仅禁止 `geek-knowledge-*` 自动创建，其他业务索引保持原行为；即使外部服务允许自动创建，UUID 防护仍有真实故障回归。

真实 embedding 服务需独立部署。Ollama 示例为 `EMBEDDING_URL=http://<host>:11434/v1`、`EMBEDDING_MODEL=bge-m3:latest`、`KNOWLEDGE_REQUIRE_SEMANTIC_GATE=true`。HF 兼容服务须使用其实际模型名称。0.62 是当前 BGE-M3 DEV 校准值，更换模型或语料后需重新校准；TEST 无答案误召回 33.3% 尚未达到暂定 20% 门槛。未配置 embedding 的 BM25 兼容模式也未通过该质量门槛。

`LLM_HEADER_TIMEOUT_MS`、`LLM_FIRST_BYTE_TIMEOUT_MS`、`LLM_BODY_IDLE_TIMEOUT_MS`、`LLM_TOTAL_TIMEOUT_MS` 与 `LLM_MAX_OUTPUT_TOKENS` 均传入 Compose 的 AI 服务。日志与 Trace 不保存 Prompt 或用户 JWT。

## 安全门禁范围

源码依赖和实际 AI 运行镜像都比较基线与当前提交，新增 HIGH/CRITICAL 以及 HIGH 升为 CRITICAL 会使 CI 失败。运行镜像基线使用对应旧提交的 Jar 和 Dockerfile，以同一扫描标签和同一漏洞数据库比较 OS 与嵌套 Jar；报告包含实际镜像 ID 和提交标签。现有漏洞仍需平台治理，门禁成功不代表零漏洞。

首次 AI 镜像扫描发现 10 条 CRITICAL、33 条 HIGH，其中 Guava CVE-2026-102554 未被源码扫描列出。本轮将常规 Maven Guava 依赖固定到 [33.7.2-jre](https://github.com/google/guava/releases/tag/v33.7.2) 并通过完整验证；运行镜像仍从 `nacos-client-2.4.2.jar` 检出内嵌的 Guava 32.1.3-android，这种 shaded 副本不能被 POM 覆盖。基线与当前镜像均为 43 条发现，新增为 0，不宣称该 CVE 已彻底修复；Nacos/平台升级保留为独立工作。运行镜像差异检查已经具有阻断作用。

## Batch 01 · 跨店履约与退货归属迁移

### 本机库只读盘点结果

- 对当前本地 Compose MySQL 执行只读审计：`geek_inventory.inventory_fulfillment` 共 `0` 行、跨商家归属错配 `0` 行；`geek_inventory.inventory_sku_stock` 中 `warehouse_id=9001` 由 `4` 个商家（`2000`、`2001`、`2002`、`2003`）共享。
- 其他环境在执行迁移前，必须先运行只读盘点 SQL，按 `PICKING`（未发货）、`PARTIAL_SHIPPED`/`SHIPPED`（已发货）和 `COMPLETED`（已结算/完成）分别统计归属错配行：

```sql
SELECT f.status,
       COUNT(DISTINCT f.id) AS mismatched_fulfillments,
       COUNT(*) AS mismatched_items
FROM geek_inventory.inventory_fulfillment f
JOIN geek_inventory.inventory_fulfillment_item fi ON fi.fulfillment_id = f.id
JOIN geek_trade.trade_order_item oi ON oi.id = fi.order_item_id
JOIN geek_trade.trade_sub_order so ON so.id = oi.sub_order_id
WHERE f.merchant_id <> so.merchant_id
GROUP BY f.status
ORDER BY FIELD(f.status, 'PICKING', 'PARTIAL_SHIPPED', 'SHIPPED', 'COMPLETED');
```

- 仅允许对未进入发货流程的 `PICKING` 错配行在维护窗口内清理或按 `(order_no, merchant_id, warehouse_id)` 重建；**历史上已发货（`PARTIAL_SHIPPED`/`SHIPPED`）或已结算（`COMPLETED`）的错配记录涉及物流轨迹与商家结算口径，未经业务明确授权不得自动改写。**

### 分阶段发布顺序

1. 部署数据库迁移 `V7__fulfillment_merchant_warehouse_scope.sql`，将 `inventory_fulfillment` 唯一键从 `uk_fulfillment_order_warehouse(order_no, warehouse_id)` 切换为 `uk_fulfillment_order_merchant_warehouse(order_no, merchant_id, warehouse_id)`。
2. 暂停旧版 `geek-trade` 中仍在按旧 `(orderNo, warehouseId)` 分组写履约单的 `CREATE_FULFILLMENT` 补偿/定时工作器，避免新旧分组规则并发混写。
3. 升级并启动 `geek-inventory-fulfillment`（按 `(order_no, merchant_id, warehouse_id)` 建单与幂等校验，且仓审联动携带履约归属与发货数量明细）和 `geek-aftersale-service`（仓审入库前置校验商家、订单号、订单行及可退已发数量）。
4. 升级并启动新版 `geek-trade`（`PaymentService.createFulfillments` 按 `(merchantId, warehouseId)` 分组建单、`OrderService.activate` 按商家归属匹配 `sub_order_id`）。
5. 恢复 `CREATE_FULFILLMENT` 工作器，并执行 `scripts/db-consistency-check.ps1` 核对 `fulfillment_merchant_ownership_mismatch = 0`。

### 回退边界

- 一旦新版本在任意同订单同仓场景下写入了多商户履约记录（即同一 `(order_no, warehouse_id)` 下存在多条不同 `merchant_id` 的记录），**不可直接回退 `V7` 或恢复旧唯一键 `uk_fulfillment_order_warehouse(order_no, warehouse_id)`**；必须先对这些同订单同仓多商户记录完成业务对账、分单归并与冲突消解后，才能恢复旧唯一约束并回退二进制。

## Batch 10 · 隔离故障恢复演练与发布回退边界

### 演练实测记录（2026-12-09）

- **告警规则单测**：`promtool test rules recovery-alerts.test.yml` 通过（`SUCCESS`，覆盖 `TradeRecoveryBacklogAged`、`TradeRecoveryManualAttention`、`TradeRecoveryLeaseExpired`、`TradeLateReturnPending`、`DomainEventDeadLetters`）。
- **隔离恢复演练**：`python scripts/service-recovery-check.py` 在一次性 MySQL 8.4 / RabbitMQ 4.0 容器中运行 7 个真实服务进程，总耗时 **139.48s**，3/3 场景全部通过（`payment_recovery=PASS`、`refund_recovery=PASS`、`broker_recovery=PASS`）：
  - **支付回调后 Trade 进程崩溃恢复**：恢复耗时 **12.07s**，恢复后积压最老时长 **0s**，重复支付回调命中 `replay=true`，仅生成 1 条履约单（零重复副作用）。
  - **退款期间 Settlement 进程中断恢复**：恢复耗时 **14.81s**（至售后单 `COMPLETED`），恢复后积压最老时长 **0s**，3 次幂等重试绑定同一 `refundNo`，零重复扣账。
  - **RabbitMQ 中断与重放恢复**：Broker 重启后 **< 5s** 恢复消费，Outbox 积压与 DLQ 深度均清零，`event_consume_log` 保证零重复消费副作用。
- **结构化关联日志**：订单创建（`OrderService`）、支付与履约（`PaymentService`、`FulfillmentController`）、退款同步（`RefundService`、`AftersaleRefundJob`）与商品索引（`SearchService`）均已输出带 `orderNo` / `requestId` / `eventId` 的结构化日志，零 PII、指标标签低基数有界。

### 人工介入路径与数据/应用回退兼容边界

- **人工介入路径**：
  1. 触发 `TradeRecoveryManualAttention`（`state="MANUAL"`）或 `TradeLateReturnPending` 时，按 `orderNo` / `paymentNo` 核对 `trade_compensation_task` 与只读视图 `trade_historical_refund_reconciliation`，严禁未经渠道对账直接篡改历史 `SUCCESS` 记录。
  2. 触发 `DomainEventDeadLetters` 时，由 `SYSTEM_ADMIN` 调用 Trade/Inventory 死信管理接口按白名单分批重放（单批 ≤ 100 条，保持 `eventId` 不变，确认原队列入队后再 ACK 死信）。
- **数据 / 应用回退兼容边界**：
  - **不可直接回退旧二进制/旧 Schema**：Trade V8/V9（`PAYMENT_AFTER_CLOSE` 按 `paymentNo` 索引）、Inventory V7（`(order_no, merchant_id, warehouse_id)` 多商户同仓唯一键）、AI V7–V9（候选激活与 `index_uuid`）写入新格式数据后，必须向前修复发布，不得直接回滚旧二进制或强退 Flyway 迁移。
  - **可独立按镜像回退**：无状态前端 SPA（`mall-web`、`admin-web`、`mobile-uniapp`、`ops-screen`）、网关路由、以及仅增加关联日志/告警规则的观测变更，可按不可变镜像标签独立回退且不影响数据兼容性。
