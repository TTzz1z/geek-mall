# 极客商城（Geek Mall）

## 项目定位

Geek Mall 是面向数码消费场景的本地可运行电商演示仓库。它用 Spring Cloud 微服务和 Vue 多端前端展示浏览、搜索、购物车、下单、模拟支付、库存履约、售后、运营和受控 AI 导购。

项目用于作品展示、学习和本地验收，不是已上线的生产商城。核心文档索引：

- 产品范围：[`PRODUCT.md`](PRODUCT.md) ｜ 工程说明：[`ENGINEERING.md`](ENGINEERING.md) ｜ 验收说明：[`docs/ACCEPTANCE.md`](docs/ACCEPTANCE.md)
- 发布验收一页摘要：[`docs/release-acceptance-summary.md`](docs/release-acceptance-summary.md)
- 经营指标字典：[`docs/metrics-dictionary.md`](docs/metrics-dictionary.md) ｜ 安全访问矩阵：[`docs/security-access-matrix.md`](docs/security-access-matrix.md) ｜ 迁移与恢复：[`docs/recovery-rollout.md`](docs/recovery-rollout.md)

## 核心亮点

- **跨店多仓与交易闭环**：支持购物车结算与商品详情页「立即购买」（`BUY_NOW`）直通报价（不读写购物车、乱序防错）；一笔模拟支付按 `(merchantId, warehouseId)` 生成跨店多仓履约单，支持分批发货、仓审退货归属校验与按分守恒部分退款（末件吸收尾差、结算幂等冲抵）。
- **多端协同与任务队列**：4 端前端（`mall-web`、`admin-web`、`mobile-uniapp`、`ops-screen`）通过共享包统一金额与状态语义，后台明确区分正常「待拣货（`PICKING`）」与「缺货阻断（`STOCKOUT_BLOCKED`）」，大屏实行 `LIVE`/`SEED` 指标隔离与单源独立降级。
- **纵深安全与租户隔离**：管理端采用同源 `HttpOnly` Cookie + 双提交 `X-CSRF-Token` 会话（零 `localStorage` 令牌、刷新轮换与复用整族吊销），网关阻断外部 `/internal/` 路径；商家订单与履约按 JWT `merchantId` 严格隔离，并提供 11 业务库运行/迁移最小权限脚本。
- **受控 AI 导购与字段级证据门禁**：商品实时报价强制路由商品业务接口（屏蔽文档历史价），知识问答经由 `FieldEvidenceGrounder` 字段级证据门禁接地（Batch 09 离线留出集无答案误召回率 `0/12` 与 `0/16`，`$0.00` 远程付费调用）；高风险交易动作由代码拒绝。
- **可复现交付与全链路验收**：Compose、`Dockerfile.prebuilt` 本地增量构建、事件契约、16 项数据库一致性对账、7 真实进程故障恢复演练及 Playwright API / 四端浏览器 / 跨店主场景 E2E 集中在同一仓库。

## 技术栈

| 层 | 技术 |
|---|---|
| 后端 | Java 21、Spring Boot 3.3.5、Spring Cloud 2023.0.3、Spring Cloud Alibaba 2023.0.3.2、Maven |
| 数据与中间件 | MySQL 8.4、Redis 7.4、RabbitMQ 4.0、Elasticsearch 8.17、MinIO、Nacos、Flyway |
| 前端 | Vue 3、TypeScript、Vite 5、pnpm 11.8、Element Plus、uni-app、ECharts |
| 测试与交付 | JUnit、Testcontainers、Vitest、Playwright（API + 4 端浏览器 E2E）、JMeter、Docker Compose、GitHub Actions、Trivy |
| 观测 | Prometheus（含告警规则单测）、Grafana、Jaeger |

## 架构图

```mermaid
flowchart TB
  U["浏览器 / H5"] --> FE["mall-web :8088<br/>admin-web :8089（Cookie+CSRF）<br/>mobile-uniapp :8090<br/>ops-screen :8091"]
  FE -->|"同源 /api 反向代理（阻断 /internal/）"| GW["geek-gateway :8080（Compose 内网）"]
  GW --> AUTH["auth-system :9001<br/>Cookie+CSRF / 刷新轮换 / 撤销"]
  GW --> PRODUCT["merchant-product :9002<br/>多SKU投影 / 上传校验"]
  GW --> INVENTORY["inventory-fulfillment :9003<br/>按 (merchantId, warehouseId) 分单"]
  GW --> SEARCH["search-recommend :9004<br/>ID 对账 / 别名原子切换"]
  GW --> TRADE["trade :9005<br/>BUY_NOW / 跨店子单 / 按分守恒退款"]
  GW --> MEMBER["member :9006"]
  GW --> MARKETING["marketing :9007<br/>MySQL 秒杀 / A/B 流量分流"]
  GW --> AFTERSALE["aftersale :9008<br/>归属校验 / 退款台账"]
  GW --> SERVICE["service-center :9009<br/>原子坐席容量 / SLA 联查"]
  GW --> SETTLEMENT["settlement :9010<br/>LIVE/SEED 隔离指标 / 幂等冲抵"]
  GW --> AI["ai :9011<br/>实时报价路由 / FieldEvidenceGrounder"]
  AUTH & PRODUCT & INVENTORY & SEARCH & TRADE & MEMBER & MARKETING & AFTERSALE & SERVICE & SETTLEMENT & AI --> INFRA["11 独立 MySQL 库 / Redis / RabbitMQ / Elasticsearch / MinIO / Nacos"]
```

默认 Compose 只把四个前端端口绑定到 `127.0.0.1`；Gateway、业务服务和中间件留在 Compose 网络。需要本机调试中间件时，叠加 `docker-compose.debug.yml`。

## 运行方式

环境要求：JDK 21、Maven 3.8+、Node.js 22、pnpm 11.8.0，以及支持 `docker compose` 的 Docker Desktop。

首次运行或需要重新构建镜像：

```powershell
Copy-Item .env.example .env
docker compose -f docker-compose.yml config --quiet
docker compose up -d --build
```

每次正式演示前建议先执行确定性快速重置。它只操作本机 `geek-mall` Compose 项目，重建业务库，通过 Flyway/Seed 恢复固定数据，等待关键服务并完成最小交易 Smoke：

```powershell
powershell -File scripts\demo-reset.ps1 `
  -Mode Fast `
  -ConfirmLocalReset RESET_GEEK_MALL_LOCAL
```

需要同时验证连续两次重置的数据数量一致时，增加 `-VerifyRepeatability`。需要完全删除本地 Compose 数据卷时使用 `-Mode Full`；完整模式只允许删除当前项目的 `mysql-data`、`redis-data`、`rabbitmq-data`、`elasticsearch-data` 和 `minio-data`。本地业务镜像落后于源码时可增加 `-BuildImages`。两种模式均拒绝共享环境、CI、远程 Docker endpoint 或错误确认口令。

已有本地镜像时可使用演示脚本；它启动基础设施、业务服务、商城和管理端，AI 镜像不可用时会尝试本机热加载：

```powershell
powershell -File scripts\demo-up.ps1
```

`demo-up.ps1` 默认不启动移动 H5 和运营大屏；需要时执行：

```powershell
docker compose up -d --no-build mobile-uniapp ops-screen
```

前端本机开发：

```powershell
Set-Location frontend
pnpm install --frozen-lockfile
pnpm dev:mall       # 另开终端可运行 dev:admin / dev:mobile / dev:ops
```

本地快速增量重建单个服务镜像（使用 `Dockerfile.prebuilt`，避免容器内重复下载 Maven/pnpm 依赖）：

```powershell
# 示例：重建单个后端服务（如 trade）并仅重启该容器
mvn -B -ntp -f backend/pom.xml -pl geek-trade -am -DskipTests package
docker build -f backend/Dockerfile.prebuilt --build-arg MODULE=geek-trade -t geek-mall-trade:latest backend
docker compose up -d --no-deps --no-build --force-recreate trade

# 示例：重建单个前端应用（如 mall-web）
pnpm --dir frontend --filter @geek-mall/mall-web build
docker build -f frontend/Dockerfile.prebuilt --build-arg APP=mall-web -t geek-mall-mall-web:latest frontend
docker compose up -d --no-deps --no-build --force-recreate mall-web
```

### 四端访问入口与跨店主场景演示索引

| 应用 | 本地入口 | 典型演示角色与核心路径 |
|---|---|---|
| PC 商城 (`mall-web`) | `http://127.0.0.1:8088/` | `shopper`：搜索选规格 → 立即购买/购物车结算（查应付额与包裹数）→ 模拟支付 → 原生售后列表/详情/退货物流 → AI 导购 |
| 管理/商家端 (`admin-web`) | `http://127.0.0.1:8089/` | `merchant_a` / `merchant_b`：待拣货/待发货/待审核队列与分商家结算；`admin`：平台仲裁、客服 SLA、搜索重建与 A/B 实验 |
| 移动 H5 (`mobile-uniapp`) | `http://127.0.0.1:8090/` | `shopper`：去重首屏浏览 → 窄屏下单与支付返回 → 订单/售后进度 → 会话级 AI 导购 |
| 运营大屏 (`ops-screen`) | `http://127.0.0.1:8091/` | 运营值班：实时 `LIVE` 指标（与 `SEED` 隔离）、库存风险与客服 SLA 单源独立降级与恢复 |

**跨店多仓主场景一键自动化演练**（买家跨 `merchant_a` 2 仓 + `merchant_b` 1 共享仓下单 → 1 笔支付生成 2 子单 3 履约单 → 两店分批发货 → 买家部分退款 → 客服/财务/大屏对账）：

```powershell
$env:E2E_BASE_URL='http://127.0.0.1:8088'
pnpm --dir e2e test:master
```

## 演示账号

本地 Flyway Seed 中下列账号的密码均为 `Geek@123`。它们仅用于本地演示，不能用于共享或生产环境。

| 角色 | 用户名 | 用途 |
|---|---|---|
| 买家 | `shopper` | 商城浏览与下单 |
| 平台管理员 | `admin` | 平台管理 |
| 商家 | `merchant_a` / `merchant_b` | 商家工作台和租户隔离演示 |
| 运营 | `operator` | 平台运营功能 |
| 商品运营 | `product_admin` | 商品管理与自营代运营 |
| API 验收 | `e2e_tester` | 冒烟脚本专用，避免污染买家购物车 |

## 截图

截图单独成块展示（不再塞进表格单元格），方便在 GitHub 上直接看清界面。

### 商城首页

<img src="docs/images/mall-home.png" alt="商城首页" width="920" />

### 商品详情（销售价与立即购买）

<img src="docs/images/mall-product-detail.png" alt="商品详情" width="920" />

### 原生售后详情与按分退款日志

<img src="docs/images/mall-order-aftersale.png" alt="原生售后详情与按分退款日志" width="920" />

### AI 导购

<img src="docs/images/mall-ai-shopping.png" alt="AI 导购" width="920" />

### 移动 H5（首两屏去重）

<img src="docs/images/mobile-home.png" alt="移动 H5" width="420" />

### 订单履约队列（区分待拣货与缺货阻断）

<img src="docs/images/admin-fulfillment-queues.png" alt="订单履约队列" width="920" />

### 商家商品

<img src="docs/images/merchant-products.png" alt="商家商品" width="920" />

### 运营大屏（LIVE 实时明细聚合与单源风险雷达）

<img src="docs/images/ops-screen-live.png" alt="运营大屏" width="920" />

### 管理后台 Dashboard

<img src="docs/images/admin-dashboard.png" alt="管理后台 Dashboard" width="920" />

### 后台首页装修

<img src="docs/images/admin-cms-home.png" alt="后台首页装修" width="920" />

截图索引见 [`docs/images/README.md`](docs/images/README.md)。商品封面和远程图片来源见 [`frontend/apps/mall-web/public/covers/ATTRIBUTION.md`](frontend/apps/mall-web/public/covers/ATTRIBUTION.md)。


## 验收命令

后端、前端、Compose 和契约检查：

```powershell
Set-Location backend
mvn -B -ntp verify
Set-Location ..\frontend
pnpm install --frozen-lockfile
pnpm typecheck
pnpm test
pnpm build
Set-Location ..
docker compose -f docker-compose.yml config --quiet
powershell -File scripts\contract-check.ps1
```

默认 Compose 不向宿主机发布 Gateway 8080。服务启动后，API、四端浏览器、跨店主场景与数据库一致性验收应通过商城 nginx 代理：

```powershell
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

隔离故障恢复演练（一次性 MySQL/RabbitMQ 容器 + 7 真实业务进程，不修改当前 Compose 数据卷）：

```powershell
python scripts\service-recovery-check.py
```

这些命令会重新生成被 Git 忽略的 `target/`、`dist/`、`reports/` 等产物。每项断言、Batch 09 检索评测与未覆盖范围见 [`docs/ACCEPTANCE.md`](docs/ACCEPTANCE.md) 及 [`docs/release-acceptance-summary.md`](docs/release-acceptance-summary.md)。

## 已知边界

- 微信和支付宝适配器默认关闭；验收只使用 `SIMULATED`，没有真实扣款或真实渠道退款到账。发票结果也是模拟签发，不连接税控系统。
- Batch 09 检索评测在离线/本地 `BM25 + FieldEvidenceGrounder` 下将原始 12 题与新增 16 题无答案留出集误召回率均降至 `0.00%`（`$0.00` / `0` 次远程付费 LLM 调用）；Milvus 仍为配置骨架，启用真实 Embedding 或远程大模型时需另行部署并校准（见 [`retrieval-v3.md`](backend/geek-ai/src/main/resources/eval/retrieval-v3.md)）。
- Playwright 已覆盖 API、4 端 Chromium 浏览器回归（`test:browser`）与跨店主场景（`test:master`），但仍不包含跨浏览器矩阵（Firefox/WebKit）、像素级视觉回归或移动/小程序真机测试。
- 未验证生产级容量、长稳、多活容灾、真实支付回调、第三方退货承运商及换货/维修闭环。
- `docker-compose.yml` 是回环地址上的本地演示配置，不应直接通过公网隧道或端口映射暴露。共享环境必须更换占位密钥、切换 11 库最小权限账号（见 [`docs/security-access-matrix.md`](docs/security-access-matrix.md)）并重新评审入口、TLS、认证和网络策略。
- 商品封面中的 Unsplash 图片适用单独的 Unsplash License，不由根目录 MIT License 重新许可。
