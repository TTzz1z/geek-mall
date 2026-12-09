# Geek Mall 安全访问矩阵与权限治理规范

> 适用范围：Gateway (`geek-gateway`)、身份权限服务 (`geek-auth-system`)、11 个业务微服务与数据库、管理后台 (`admin-web`) 及对象存储 (`MinIO`)。
> 审计基线：基于当前仓库源码逐层核对网关过滤、方法级 `@PreAuthorize`、租户/对象归属校验、上传校验与日志/指标脱敏。

---

## 1. 身份模型与纵深防御层次

### 1.1 主体身份分类

| 身份类别 | 认证凭据 | JWT `audience` / 角色 | 数据范围 (`data_scope`) | 典型代表 |
|---|---|---|---|---|
| **Guest（访客）** | 无 | 无 | 仅公开只读商品/搜索/店铺/CMS/秒杀场次 | 未登录浏览者、已签名的支付渠道回调 |
| **Buyer（买家）** | `Authorization: Bearer` | `USER` / `ROLE_USER` | `SELF`（严格绑定 `principal.userId()`） | `shopper`、`e2e_tester`、注册用户 |
| **Merchant（商家）** | `HttpOnly Cookie + CSRF` 或 `Bearer` | `BACKOFFICE` / `ROLE_MERCHANT` | `MERCHANT`（严格绑定 `TenantContext.requireMerchantId()` / `shopId`） | `merchant_a` (2001/3001)、`merchant_b` (2002/3002) |
| **CS（客服坐席）** | `HttpOnly Cookie + CSRF` 或 `Bearer` | `BACKOFFICE` / `ROLE_CS_AGENT` | `PLATFORM`（限定客服会话/工单/SLA/工单上下文） | 客服坐席角色（预留方法级 RBAC，当前可由 `SYSTEM_ADMIN` / `OPS` 协同受理） |
| **Platform Admin（平台管理员）** | `HttpOnly Cookie + CSRF` 或 `Bearer` | `BACKOFFICE` / `ROLE_SYSTEM_ADMIN`、`ROLE_OPS`、`ROLE_PRODUCT_ADMIN` | `PLATFORM`（`OPS`/`PRODUCT_ADMIN` 代运营自营店 `merchantId=2000`） | `admin` (`*`)、`operator` (`OPS`)、`product_admin` (`PRODUCT_ADMIN`) |
| **Internal Service（内部服务）** | `X-Internal-Key`（仅内网直连） | 服务间共享密钥，禁止经由网关暴露 | 仅限内网服务间受控调用 | `trade -> member/inventory/settlement`、`aftersale -> trade`、`inventory -> aftersale`、`product -> ai` |

### 1.2 三层访问控制链

1. **边缘网关层 (`geek-gateway`)**：
   - **阻断外部访问内部接口**：任何包含 `/internal/` 的路径（含 `/api/v1/internal/**`、`/api/v1/products/internal/**`）在网关层直接返回 `403 AU40304`，绝不透传至下游。
   - **凭据解析与双模兼容**：优先解析 `Authorization: Bearer <token>`（100% 兼容 API / E2E / 小程序 / 前台客户端）；无 Bearer 头时解析同源 `HttpOnly` Cookie `geek_access_token`，并在通过后向下游注入 `Authorization: Bearer <token>`。
   - **实时撤销校验**：查询 Redis `auth:user:disabled:<userId>`（账号停用）及 `auth:token:revoked:<sha256(accessToken)>`（退出登录），命中即返回 `401 AU40101`。
   - **Cookie 写操作 CSRF 防护**：当请求经由 `geek_access_token` Cookie 认证且为变更方法（`POST` / `PUT` / `PATCH` / `DELETE`）时，强制要求双提交 `geek_csrf` Cookie 与 `X-CSRF-Token` 请求头恒定时间一致，不匹配返回 `403 AU40302`。
2. **服务鉴权层 (`ServiceWebConfiguration` / `AuthConfiguration` + `@PreAuthorize`)**：
   - 校验 JWT 签名、签发者 (`geek-mall`) 与过期时间，注入 `AuthPrincipal` 与 `TenantContext.setMerchantId(principal.merchantId())`。
   - 控制器方法级 `@PreAuthorize` 校验角色/权限码，内部接口校验 `X-Internal-Key`。
3. **对象归属与租户数据层（SQL 条件）**：
   - 买家数据强制 `WHERE user_id = principal.userId()`。
   - 商家数据强制 `WHERE merchant_id = TenantContext.requireMerchantId()` 或 `TenantContext.assertAccessible(ownerMerchantId)`。
   - 禁止相信请求体/路径中的伪造 `userId` 或 `merchantId` 覆盖令牌上下文。

---

## 2. 角色 × 资源 × 操作权限矩阵

> 图例：`允许(本人)` = 仅限 `user_id = principal.userId()`；`允许(本商)` = 仅限 `merchant_id = principal.merchantId()`；`允许(自营)` = 仅限自营店 `merchant_id=2000`；`拒绝(401)` = 匿名拒访；`拒绝(403)` = 角色/租户越权拒绝。

| 资源域与核心端点 | 操作 | Guest | Buyer (`USER`) | Merchant (`MERCHANT`) | CS (`CS_AGENT`) | Platform Admin (`SYSTEM_ADMIN` / `OPS` / `PRODUCT_ADMIN`) | Internal Service (`X-Internal-Key`) | 对象归属 / 防护说明 |
|---|---|---|---|---|---|---|---|---|
| **1. 收货地址 (`geek-member`)**<br>`/api/v1/user/addresses/**`<br>`/api/v1/internal/member/addresses/{id}` | 查询/新增/修改/删除/设默认 | 拒绝(401) | **允许(本人)** | 拒绝(403) | 拒绝(403) | 拒绝(403) | 拒绝(无 JWT) | `AddressController` 强制 `hasRole('USER')` 且所有 SQL 绑定 `AND user_id = p.userId()` |
| | 结算快照按 `id+userId` 读取 | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | **允许(内网)** | `AddressInternalController` 校验 `X-Internal-Key` + `WHERE id=? AND user_id=?`；网关阻断 `/internal/` |
| **2. 订单与支付 (`geek-trade`)**<br>`/api/v1/trade/orders/**`<br>`/api/v1/payments/**`<br>`/api/v1/merchant/orders/**`<br>`/api/v1/admin/trade/**`<br>`/api/v1/internal/trade/**` | 下单/查订单列表与详情/取消/发起支付/模拟支付 | 拒绝(401) | **允许(本人)** | 拒绝(403) | 拒绝(403) | 拒绝(403) | 拒绝 | `OrderController` / `PaymentController` 强制 `hasRole('USER')` + `user_id = p.userId()` |
| | 支付渠道回调 `POST /api/v1/payments/callback/{channel}` | **允许(须验签)** | 需渠道签名 | 需渠道签名 | 需渠道签名 | 需渠道签名 | 需渠道签名 | `PaymentService` 校验 `X-Payment-Signature` HMAC 签名与金额一致，未签名回调拒绝 |
| | 商家订单列表/子单详情 `/api/v1/merchant/orders/**` | 拒绝(401) | 拒绝(403) | **允许(本商)** | 拒绝(403) | 拒绝(403) | 拒绝 | `MerchantOrderController` 强制 `hasRole('MERCHANT')` + `TenantContext.requireMerchantId()` |
| | Outbox 重试/对账 `/api/v1/admin/trade/**` | 拒绝(401) | 拒绝(403) | 拒绝(403) | 拒绝(403) | **仅 `SYSTEM_ADMIN`** | 拒绝 | `TradeAdminController` 强制 `hasRole('SYSTEM_ADMIN')` |
| | 内部订单快照/履约状态回写 `/api/v1/internal/trade/**` | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | **允许(内网)** | `InternalServiceAccess.require` 校验 `X-Internal-Key`，订单快照仍强绑定 `userId` |
| **3. 履约与物流 (`geek-inventory-fulfillment`)**<br>`/api/v1/logistics/**`<br>`/api/v1/merchant/fulfillments/**`<br>`/api/v1/warehouse/fulfillments/**`<br>`/api/v1/admin/fulfillments/**`<br>`/api/v1/internal/fulfillments` | 买家查订单履约/包裹轨迹/确认收货 | 拒绝(401) | **允许(本人)** | 拒绝(403) | 拒绝(403) | 拒绝(403) | 拒绝 | 强制 `hasRole('USER')` + `WHERE f.user_id = p.userId()` |
| | 商家履约列表/详情/发货/仓审收退货 | 拒绝(401) | 拒绝(403) | **允许(本商)** | 拒绝(403) | 拒绝(403) | 拒绝 | 强制 `hasRole('MERCHANT')` + `WHERE merchant_id = TenantContext.requireMerchantId()`；退货联动携带 `merchantId`、`orderNo` 与已发数量供售后二次校验 |
| | 平台履约监控/详情/强制拆单发货 | 拒绝(401) | 拒绝(403) | 拒绝(403) | 拒绝(403) | **`SYSTEM_ADMIN` / `OPS`** | 拒绝 | `FulfillmentController` 强制 `hasAnyRole('SYSTEM_ADMIN','OPS')` |
| | 内部建履约单 `/api/v1/internal/fulfillments` | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | **允许(内网)** | `InternalServiceAccess.require` + 校验 `(order_no, merchant_id, warehouse_id)` 唯一归属与已扣减库存一致 |
| **4. 文件上传与下载 (`geek-merchant-product` / MinIO)**<br>`/api/v1/merchant/products/{spuId}/cover`<br>`/api/v1/admin/products/spus/{spuId}/cover`<br>`/api/v1/merchant/products/{spuId}/documents/upload`<br>`/api/v1/merchant/products/{spuId}/documents/{docId}/download` | 上传商品封面（公开可读前缀 `public/covers/`） | 拒绝(401) | 拒绝(403) | **允许(本商)** | 拒绝(403) | **`PRODUCT_ADMIN`/`OPS`(自营)**；`SYSTEM_ADMIN`(仅自营封面) | 拒绝 | `UploadFileValidator.cover` 限 `<=5MB` + JPEG/PNG/WebP 扩展名/MIME/魔数校验；管理端封面接口额外校验 `isSelfOperated(spuId)`；记录 `product_file_upload` 审计日志 |
| | 上传私有商品资料（`private/documents/`） | 拒绝(401) | 拒绝(403) | **允许(本商)** | 拒绝(403) | **`PRODUCT_ADMIN`/`OPS`(自营)** | 拒绝 | `UploadFileValidator.document` 限 `<=10MB` + PDF/DOCX/XLSX/TXT + OOXML ZIP 炸弹/穿越校验 + 危险双后缀拦截 |
| | 下载私有商品资料 | 拒绝(401) | 拒绝(403) | **允许(本商)** | 拒绝(403) | **`PRODUCT_ADMIN`/`OPS`(自营)** | **允许(AI 内部解析)** | 服务端校验 `owner(spuId)` (`TenantContext.assertAccessible`) + 仅允许 `minio://<bucket>/private/documents/...` + 强制 `Content-Disposition: attachment`；MinIO 桶策略禁止匿名读 `private/*` |
| | 公开读取商品封面 | **允许(仅 `public/covers/*`)** | 允许 | 允许 | 允许 | 允许 | 允许 | `DocumentStorageService.coverReadPolicy` 仅对 `arn:aws:s3:::<bucket>/public/covers/*` 开放 `s3:GetObject` |
| **5. 售后与退款 (`geek-aftersale-service` / `geek-trade`)**<br>`/api/v1/aftersales/**`<br>`/api/v1/merchant/aftersales/**`<br>`/api/v1/admin/arbitrations/**`<br>`/api/v1/internal/aftersales/**`<br>`/api/v1/internal/trade/refunds` | 申请售后/查列表与详情/取消/填退货单号/发起仲裁 | 拒绝(401) | **允许(本人)** | 拒绝(403) | 拒绝(403) | 拒绝(403) | 拒绝 | 申请前向 `geek-trade` 核验订单行归属该 `userId` 且已支付；写操作均绑定 `AND user_id = p.userId()` |
| | 商家审核通过/驳回/收货/完结 | 拒绝(401) | 拒绝(403) | **允许(本商)** | 拒绝(403) | 拒绝(403) | 拒绝 | 强制 `hasRole('MERCHANT')` + `WHERE merchant_id = TenantContext.requireMerchantId()` + 退款余额上限校验 |
| | 仲裁队列查看与裁决 | 拒绝(401) | 拒绝(403) | 拒绝(403) | 拒绝(403) | 查：`SYSTEM_ADMIN`/`OPS`<br>裁决：**仅 `SYSTEM_ADMIN`** | 拒绝 | 裁决严格限定 `hasRole('SYSTEM_ADMIN')`，所有状态流转写入 `aftersale_log` |
| | 内部仓审收货 & 内部执行退款 | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | **允许(内网)** | 仓审强校验 `merchantId`、`orderNo`、`orderItemId`、已发数量上限；退款接口校验 `X-Internal-Key` |
| **6. 知识文档与 AI (`geek-ai`)**<br>`/api/v1/ai/**`<br>`/api/v1/admin/ai/**`<br>`/api/v1/internal/ai/knowledge/product-sync` | 发起会话/对话/SSE/取消轮次/工具确认与取消 | 拒绝(401) | **允许(本人)** | 允许(本人会话) | 会话只读(员工) | 允许(本人/员工只读会话) | 拒绝 | 会话写入与工具确认强制匹配创建者 `user_id`；L4 风险工具（如 `pay_order`）策略层强制 `DENIED` |
| | 知识入库/索引状态与重建/版本激活/检索评测/调用日志与指标 | 拒绝(401) | 拒绝(403) | 拒绝(403) | 拒绝(403) | **`SYSTEM_ADMIN` / `OPS`**（商品知识状态含 `PRODUCT_ADMIN`；固定评测运行仅 `SYSTEM_ADMIN`） | 拒绝 | `KnowledgeAdminController` 强制 `hasAnyRole('SYSTEM_ADMIN','OPS')`；日志与 Trace 不记录 Prompt 与 JWT |
| | 内部商品知识同步 `/api/v1/internal/ai/knowledge/product-sync` | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | **允许(内网)** | `X-Internal-Key` 校验，网关层禁止外部直达 |
| **7. 客服工单与会话 (`geek-service-center`)**<br>`/api/v1/service/**`<br>`/api/v1/admin/service/**`<br>`/api/v1/user/messages`<br>`/api/v1/internal/service/**` | 发起会话/发消息/关闭重开/提工单/查通知 | 拒绝(401) | **允许(本人)** | 拒绝(403) | 会话收发/关重开 | `SYSTEM_ADMIN` 可介入 | 拒绝 | 买家仅能读写 `user_id = p.userId()` 会话/工单/通知；`/messages/send` 非管理员只能发给自己 |
| | 工单详情查看 `/api/v1/service/tickets/{ticketNo}` | 拒绝(401) | **允许(本人)** | **允许(关联本商工单)** | **允许** | **`SYSTEM_ADMIN` / `OPS`** | 拒绝 | 非员工主体严格校验 `owner == userId \|\| ticket.merchant_id == TenantContext.requireMerchantId()` |
| | 工单分派/转派/解决/关闭/重开 & 会话分配转接 | 拒绝(401) | 仅本人关闭/重开 | 拒绝(403) | **允许** | **仅 `SYSTEM_ADMIN`**（分派/转派/解决） | 拒绝 | 坐席写操作限定 `hasAnyRole('SYSTEM_ADMIN','CS_AGENT')` |
| | 工单总表/SLA 违约巡检/案件上下文联查 | 拒绝(401) | 拒绝(403) | 拒绝(403) | **允许** | **`SYSTEM_ADMIN` / `OPS`** | 拒绝 | 强制 `hasAnyRole('SYSTEM_ADMIN','CS_AGENT','OPS')` |
| | 内部售后阶段同步 & 站内通知发送 | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | **允许(内网)** | `InternalServiceAccess.require` 校验 `X-Internal-Key` |
| **8. 结算与导出 (`geek-settlement`)**<br>`/api/v1/merchant/settlements/**`<br>`/api/v1/merchant/withdrawals/**`<br>`/api/v1/admin/settlements`<br>`/api/v1/admin/withdrawals/**`<br>`/api/v1/user/invoices/**`<br>`/api/v1/internal/settlement/**` | 生成/查询/确认结算单、余额、保证金、提现申请、商家经营看板 | 拒绝(401) | 拒绝(403) | **允许(本商)** | 拒绝(403) | 拒绝(403) | 拒绝 | 全部强制 `hasRole('MERCHANT')` + `WHERE merchant_id = TenantContext.requireMerchantId()`；**列表与详情投影均不回传 `bank_snapshot`** |
| | 平台结算单/提现单查询（及未来结算导出） | 拒绝(401) | 拒绝(403) | 拒绝(403) | 拒绝(403) | 查：`SYSTEM_ADMIN` / `OPS`<br>提现审批：**仅 `SYSTEM_ADMIN`** | 拒绝 | 当前无独立 CSV/Excel 导出接口，JSON 查询均剥离 `bank_snapshot`；未来新增导出须限定 `SYSTEM_ADMIN`/`OPS`（或本商范围）并对银行卡/手机号脱敏及防范表格公式注入 |
| | 用户发票抬头与开票记录 `/api/v1/user/invoices/**` | 拒绝(401) | **允许(本人)** | 拒绝(403) | 拒绝(403) | 拒绝(403) | 拒绝 | 强制 `hasRole('USER')` + `WHERE user_id = p.userId()` |
| | 内部订单完结入账 & 退款冲抵 | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | 拒绝(403 网关) | **允许(内网)** | 校验 `X-Internal-Key` + 订单行锁与幂等键防重 |
| **9. 身份与权限治理 (`geek-auth-system`)**<br>`/api/v1/auth/**`<br>`/api/v1/admin/menus/**`<br>`/api/v1/admin/users/**`<br>`/api/v1/admin/roles/**`<br>`/api/v1/admin/audit-logs` | 登录/注册/刷新 | **允许** | 允许 | 允许 | 允许 | 允许 | — | 刷新强制单次轮换并检测复用；Cookie 刷新强制 CSRF 校验 |
| | 退出登录/当前会话/本人菜单 | 拒绝(401) | 允许 | 允许 | 允许 | 允许 | — | 退出即撤销 Refresh Token 与 Redis Access Token 黑名单，并清除全部认证/CSRF Cookie |
| | 查用户/角色/菜单目录/审计日志 | 拒绝(401) | 拒绝(403) | 拒绝(403) | 拒绝(403) | 须具备 `system:user:view`（`SYSTEM_ADMIN`） | 拒绝 | `@PreAuthorize("@rbac.has('system:user:view')")` |
| | 停启用用户/修改角色菜单授权 | 拒绝(401) | 拒绝(403) | 拒绝(403) | 拒绝(403) | **仅 `SYSTEM_ADMIN`** | 拒绝 | `@PreAuthorize("hasRole('SYSTEM_ADMIN')")`；停用即吊销该用户所有 Refresh Token 并写入 Redis 停用键 |

---

## 3. 管理端会话、轮换、撤销与 CSRF 方案

### 3.1 会话与令牌生命周期

| 项目 | 配置 / 实现 | 说明 |
|---|---|---|
| Access Token (`JWT HS256`) | TTL `15m`（`geek.auth.access-ttl`） | 含 `sub(userId)`、`username`、`aud`、`merchantId`、`shopId`、`roles`、`permissions` |
| Refresh Token | TTL `7d`（`geek.auth.refresh-ttl`），数据库仅存 `SHA-256` 哈希 | 32 字节 `SecureRandom` URL-safe Base64 高熵随机串 |
| Refresh Rotation（刷新轮换） | `POST /api/v1/auth/refresh` 原子标记旧令牌 `revoked_at` 并签发新刷新令牌 | 旧令牌再次使用即触发**复用检测（Reuse Detection）**：拒绝（`401 AU40103`）、吊销同 `(user_id, device_id)` 令牌族并写入 `AUTH/REFRESH_REUSE` 审计日志 |
| 主动退出撤销 | `POST /api/v1/auth/logout` | 同时撤销 DB 中 Refresh Token、向 Redis 写入 `auth:token:revoked:<sha256(accessToken)>`（TTL=`access-ttl`）并清除 3 个 Cookie |
| 账号停用即时撤销 | `POST /api/v1/admin/users/{id}/status?status=DISABLED` | 撤销该用户全部未过期 Refresh Token + 写入 Redis `auth:user:disabled:<userId>` + 记录 `USER_DISABLE` 审计日志；网关与认证服务即刻返回 `401` |

### 3.2 同源 Cookie + 双提交 CSRF 与 Bearer 双模兼容

管理后台在 Docker Compose / 生产环境通过同源 Nginx 反向代理访问 `/api/`（`VITE_API_BASE_URL=""`），因此落地同源 Cookie 方案并保持对 API/E2E/开发环境的 100% 兼容：

| Cookie / Header | 属性 | 作用域 | 用途 |
|---|---|---|---|
| `geek_access_token` | `HttpOnly; SameSite=Lax; Max-Age=900`（HTTPS/配置开启时附带 `Secure`） | `Path=/api` | 浏览器访问受保护接口的访问凭证，JS 不可读取，规避 XSS 窃取 |
| `geek_refresh_token` | `HttpOnly; SameSite=Lax; Max-Age=604800`（HTTPS 时 `Secure`） | `Path=/api/v1/auth` | 仅在刷新与退出路径随请求自动发送，缩小暴露面 |
| `geek_csrf` | `SameSite=Lax; Max-Age=604800`（**非 HttpOnly**，供前端读取） | `Path=/` | 双提交 CSRF 令牌，前端读取后写入 `X-CSRF-Token` 请求头 |
| `X-CSRF-Token` | HTTP 请求头 | Cookie 认证的所有写操作 (`POST`/`PUT`/`PATCH`/`DELETE`) 及 Cookie 刷新 | 网关与认证服务恒定时间比对 `geek_csrf == X-CSRF-Token`，失败返回 `403 AU40302` |
| `Authorization: Bearer <jwt>` | HTTP 请求头 | API / E2E / 移动端 / 跨端口开发回退 | 显式携带时优先认证且不触发 CSRF 校验，保证既有客户端零破坏 |

### 3.3 管理端前端 (`admin-web`) 存储与多标签页同步

- **零令牌持久化**：`admin-web/src/session.ts` 与 `api.ts` 不再向 `localStorage` 或 `sessionStorage` 写入 `accessToken` 或 `refreshToken`（启动初始化与登出时主动清理历史遗留的 `geek.admin.accessToken` / `geek.admin.refreshToken` 键）。
- **同源 Cookie 优先 + 开发期内存回退**：当检测到同源 `geek_csrf` Cookie 时，`adminApi` 仅使用 `credentials: 'include'` + `X-CSRF-Token` 及空体 Cookie 刷新；在跨端口本地 Vite 开发环境（未下发 Cookie）时，令牌仅保存在当页 JS 内存中，不落盘。
- **多标签页登出同步**：退出登录时通过 `BroadcastChannel('geek.admin.session')` 及 `localStorage` 非敏感事件键 `geek.admin.session.logout`（仅含时间戳，绝不含任何令牌或凭证）通知其他标签页立即清空内存态与非敏感 `principal` 并跳转登录。

---

## 4. 11 个业务库最小权限账号体系（运行身份 vs 迁移身份）

> SQL 迁移脚本见 [`deploy/mysql/least-privilege-transition.sql`](../deploy/mysql/least-privilege-transition.sql)，本地开发兼容初始化见 [`deploy/mysql/init-databases.sql`](../deploy/mysql/init-databases.sql)。

### 4.1 权限原则

- **运行身份 (`geek_app_<domain>`)**：仅授予**本域单库**的 DML 权限（`SELECT, INSERT, UPDATE, DELETE`）；严禁 `CREATE`、`ALTER`、`DROP`、`INDEX`、`REFERENCES`、`TRIGGER`、`GRANT OPTION`、`SUPER` 及任意跨库读取/写入权限。
- **迁移身份 (`geek_mig_<domain>`)**：仅在发布窗口或独立 Flyway 迁移阶段使用，授予**本域单库**的 DML + DDL 权限（`SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES, CREATE VIEW, SHOW VIEW, TRIGGER, CREATE TEMPORARY TABLES`），以支持表结构演进、索引、视图及 `flyway_schema_history` 管理；同样严禁跨库访问、全局 `SUPER`、`FILE`、`PROCESS` 或 `GRANT OPTION`。
- **共享过渡账号 (`geek`)**：仅保留给本地单机演示初始化 (`init-databases.sql`)；在共享/生产环境执行 `least-privilege-transition.sql` 完成切换并验证后，立即通过 `REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'geek'@'%'` 收回全部跨库超权（同时覆盖 Docker entrypoint 产生的转义授权 `` `geek\_system`.* ``）。

### 4.2 11 库权限明细表

| # | 数据库 Schema | 所属微服务 | 运行账号（应用常驻） | 运行账号最小权限 | 迁移账号（Flyway 专用） | 迁移账号权限 | Flyway 迁移路径 |
|---|---|---|---|---|---|---|---|
| 1 | `geek_system` | `geek-auth-system` | `geek_app_system` | `SELECT, INSERT, UPDATE, DELETE ON geek_system.*` | `geek_mig_system` | 本库 DML + DDL/VIEW/INDEX/TRIGGER | `backend/geek-auth-system/src/main/resources/db/migration` |
| 2 | `geek_merchant_product` | `geek-merchant-product` | `geek_app_product` | `SELECT, INSERT, UPDATE, DELETE ON geek_merchant_product.*` | `geek_mig_product` | 本库 DML + DDL/VIEW/INDEX/TRIGGER | `backend/geek-merchant-product/src/main/resources/db/migration` |
| 3 | `geek_inventory` | `geek-inventory-fulfillment` | `geek_app_inventory` | `SELECT, INSERT, UPDATE, DELETE ON geek_inventory.*` | `geek_mig_inventory` | 本库 DML + DDL/VIEW/INDEX/TRIGGER | `backend/geek-inventory-fulfillment/src/main/resources/db/migration` |
| 4 | `geek_search` | `geek-search-recommend` | `geek_app_search` | `SELECT, INSERT, UPDATE, DELETE ON geek_search.*` | `geek_mig_search` | 本库 DML + DDL/VIEW/INDEX/TRIGGER | `backend/geek-search-recommend/src/main/resources/db/migration` |
| 5 | `geek_trade` | `geek-trade` | `geek_app_trade` | `SELECT, INSERT, UPDATE, DELETE ON geek_trade.*` | `geek_mig_trade` | 本库 DML + DDL/VIEW/INDEX/TRIGGER | `backend/geek-trade/src/main/resources/db/migration` |
| 6 | `geek_member` | `geek-member` | `geek_app_member` | `SELECT, INSERT, UPDATE, DELETE ON geek_member.*` | `geek_mig_member` | 本库 DML + DDL/VIEW/INDEX/TRIGGER | `backend/geek-member/src/main/resources/db/migration` |
| 7 | `geek_marketing` | `geek-marketing` | `geek_app_marketing` | `SELECT, INSERT, UPDATE, DELETE ON geek_marketing.*` | `geek_mig_marketing` | 本库 DML + DDL/VIEW/INDEX/TRIGGER | `backend/geek-marketing/src/main/resources/db/migration` |
| 8 | `geek_aftersale` | `geek-aftersale-service` | `geek_app_aftersale` | `SELECT, INSERT, UPDATE, DELETE ON geek_aftersale.*` | `geek_mig_aftersale` | 本库 DML + DDL/VIEW/INDEX/TRIGGER | `backend/geek-aftersale-service/src/main/resources/db/migration` |
| 9 | `geek_service` | `geek-service-center` | `geek_app_service` | `SELECT, INSERT, UPDATE, DELETE ON geek_service.*` | `geek_mig_service` | 本库 DML + DDL/VIEW/INDEX/TRIGGER | `backend/geek-service-center/src/main/resources/db/migration` |
| 10 | `geek_settlement` | `geek-settlement` | `geek_app_settlement` | `SELECT, INSERT, UPDATE, DELETE ON geek_settlement.*` | `geek_mig_settlement` | 本库 DML + DDL/VIEW/INDEX/TRIGGER | `backend/geek-settlement/src/main/resources/db/migration` |
| 11 | `geek_ai` | `geek-ai` | `geek_app_ai` | `SELECT, INSERT, UPDATE, DELETE ON geek_ai.*` | `geek_mig_ai` | 本库 DML + DDL/VIEW/INDEX/TRIGGER | `backend/geek-ai/src/main/resources/db/migration` |

### 4.3 已有数据卷平滑过渡顺序

1. **阶段 A（并存创建）**：以管理员执行 `least-privilege-transition.sql` 的第一段，创建 11 组 `geek_app_*` 与 `geek_mig_*` 账号并授予上述最小权限，此时保留旧账号 `geek` 避免中断线上流量。
2. **阶段 B（迁移账号跑 Flyway）**：CI/CD 或运维作业使用 `geek_mig_<domain>` 执行 Flyway 迁移（`spring.flyway.user` / `spring.flyway.password`），应用运行数据源切换为 `geek_app_<domain>`（运行期设 `spring.flyway.enabled=false` 或独立配置 `spring.flyway.user=geek_mig_<domain>`）。
3. **阶段 C（业务与越权回归）**：验证每个服务运行账号本库 CRUD 正常、跨库 `SELECT` 拒绝、DDL (`ALTER`/`DROP`) 拒绝，且迁移账号完成 Flyway 升级无失败项。
4. **阶段 D（收回多余权限）**：执行 `least-privilege-transition.sql` 的收回段落（`REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'geek'@'%'`，彻底收回 11 库及 `geek\_system` 转义超权，仅余 `USAGE`），并重新验证服务运行正常。

---

## 5. 上传安全、对象存储、日志/指标与隐私脱敏审查结论

| 审查项 | 当前现状与源码依据 | 结论 / 后续治理要求 |
|---|---|---|
| **上传类型/大小/内容校验** | `UploadFileValidator.java`（封面 `<=5MB` JPEG/PNG/WebP；资料 `<=10MB` PDF/DOCX/XLSX/TXT）校验扩展名白名单、22 种危险双后缀拦截、路径穿越/控制字符过滤、MIME 一致性、文件魔数及 OOXML ZIP 炸弹（`<=10,000` 条目、`<=50MB` 解压上限）。 | **已满足**；新增上传场景须复用该校验器，禁止绕过直传 MinIO。 |
| **MinIO 对象可见范围** | `DocumentStorageService.coverReadPolicy` 仅开放 `public/covers/*` 匿名 `s3:GetObject`；私有资料存 `private/documents/<spuId>/<uuid>-<safeName>`，仅经鉴权与租户归属校验后由服务端流式下载并附 `Content-Disposition: attachment`；Compose 中 MinIO 仅内部 `expose`，不发布公网端口。 | **已满足**；MinIO 上游仓库已归档（现固定 `RELEASE.2025-04-22T22-12-26Z` 摘要），共享/生产部署须评估长期替代方案。 |
| **日志与 Trace 脱敏** | 全面审查 13 个后端模块日志输出：`RequestIdGlobalFilter`、`RequestLogFilter`、`ServiceRequestFilter` 仅记录 `method`、`path`/`URI`（不含 query）、`status`、`duration_ms`、`request_id`；`AuthService`、`AftersaleController`、`ProductService`、`AiTurnTelemetry` 均不打印密码、JWT、Refresh Token、手机号、地址、银行卡快照或 Prompt。 | **已满足**（已补充 `geek-auth-system` 日志脱敏防御性测试）。 |
| **Prometheus 指标标签** | `AiTurnTelemetry`、`TradeRecoveryMetrics`、`TradeDeadLetterMetrics`、`InventoryDeadLetterMetrics` 仅使用低基数技术标签（`phase`、`queue`、`task_type`），无用户 ID/令牌/联系方式。 | **已满足**。 |
| **导出与敏感字段保护** | `SettlementController` 存储 `bank_snapshot` 但不在任何商家/管理端列表与详情响应中返回；`AddressController` 仅向本人返回地址与手机号；`scripts/scan-public-secrets.py` 扫描通过，无硬编码真实密钥或本机路径。 | **已满足**；后续引入 CSV/Excel 导出功能须复用脱敏与防公式注入规范。 |
| **已识别的域外待治理项** | 1) `geek-service-center` 的 `ChatWebSocketHandler` (`/ws/service/**`) 尚未在握手与帧级校验 JWT 与会话归属；<br>2) `AddressInternalController`、`RefundController`、`ProductController`、`SettlementController`、`AiController` 中 `X-Internal-Key` 比较尚为普通 `String.equals`（建议统一改为 `InternalServiceAccess.require` 恒定时间比对）；<br>3) `frontend/apps/mall-web/src/views/OrderDetailView.vue` 仍存在 1 处 `演示环境` 文案命中 `scan-demo-hints.py`。 | 已记录于 Batch 07 审计报告，作为对外共享发布前的必改前置项。 |
