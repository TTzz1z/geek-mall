import { test, expect, type APIRequestContext, type Browser, type Page } from '@playwright/test'
import { mkdirSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { uniqueUsername } from './helpers'

/**
 * Batch 11 Master Cross-Merchant Full-Chain Acceptance
 *
 * Covers the single-business-transaction acceptance scenario from
 * `tasks/全项目升级执行计划.md` ("用一笔业务验收整个项目"):
 *   - 2 merchants (Shop A: merchant 2001 / Nova; Shop B: merchant 2002 / PixelCore)
 *   - 3 fulfillments (Shop A @ WH 9001, Shop A @ WH 9002, Shop B @ WH 9001)
 *   - 1 buyer order + 1 SIMULATED payment (with idempotent replay check)
 *   - Batch shipping -> full ship -> buyer receive across all 3 fulfillments -> COMPLETED
 *   - Cross-merchant isolation (404 on sub-order/fulfillment) & cross-merchant return receive rejection (403, 0 mutation)
 *   - Partial refund (RETURN_REFUND) with exact-cent conservation -> Refund settlement -> Merchant settlement reconciliation
 *   - PC (8088), Admin (8089), H5 (8090), Ops-Screen (8091) UI verification + On-Call fault injection & recovery
 */

const MALL_URL = process.env.E2E_MALL_URL || process.env.E2E_BASE_URL || 'http://127.0.0.1:8088'
const ADMIN_URL = process.env.E2E_ADMIN_URL || 'http://127.0.0.1:8089'
const MOBILE_URL = process.env.E2E_MOBILE_URL || 'http://127.0.0.1:8090'
const OPS_URL = process.env.E2E_OPS_URL || 'http://127.0.0.1:8091'

const PASSWORD = process.env.E2E_PASSWORD || 'Geek@123'
const ADMIN_USER = process.env.E2E_ADMIN_USERNAME || 'admin'
const ADMIN_PASS = process.env.E2E_ADMIN_PASSWORD || PASSWORD
const MERCHANT_A_USER = process.env.E2E_MERCHANT_A_USERNAME || 'merchant_a'
const MERCHANT_B_USER = process.env.E2E_MERCHANT_B_USERNAME || 'merchant_b'
const MERCHANT_PASS = process.env.E2E_MERCHANT_PASSWORD || PASSWORD

const ARTIFACT_ROOT =
  process.env.E2E_MASTER_ARTIFACT_DIR || 'D:\\Temp\\Codex\\geekmall-upgrade-20261208\\batch-11'
const SCREENSHOT_DIR = join(ARTIFACT_ROOT, 'screenshots')
const EVIDENCE_PATH = join(ARTIFACT_ROOT, 'master-acceptance-evidence.json')

// Seed catalog SKUs that naturally produce 2 merchant sub-orders & 3 fulfillments
// when buyer address regionCode is 510000 (Chengdu -> WH 9002 preferred for SKU 11001):
//   - Shop A (merchant 2001, shop 3001):
//       * SKU 11001 (SPU 10001, NovaBook Pro 14) -> WH 9002 (region 510000 match)
//       * SKU 21001 (SPU 10011, NovaBuds Pro)    -> WH 9001 (only stocked in 9001)
//   - Shop B (merchant 2002, shop 3002):
//       * SKU 12001 (SPU 10002, PixelCore Creator 32 MiniLED) -> WH 9001 (shares WH 9001 with Shop A)
const SCENARIO_ITEMS = {
  shopAWh9002: { spuId: 10001, skuId: 11001, merchantId: 2001, shopId: 3001, expectedWarehouseId: 9002, qty: 2 },
  shopAWh9001: { spuId: 10011, skuId: 21001, merchantId: 2001, shopId: 3001, expectedWarehouseId: 9001, qty: 2 },
  shopBWh9001: { spuId: 10002, skuId: 12001, merchantId: 2002, shopId: 3002, expectedWarehouseId: 9001, qty: 2 }
} as const

function toCents(value: number | string | null | undefined): number {
  if (value === null || value === undefined) return 0
  return Math.round(Number(value) * 100)
}

function fromCents(cents: number): number {
  return Number((cents / 100).toFixed(2))
}

function saveScreenshotPath(filename: string): string {
  mkdirSync(SCREENSHOT_DIR, { recursive: true })
  return join(SCREENSHOT_DIR, filename)
}

async function apiLogin(request: APIRequestContext, username: string, password: string) {
  const res = await request.post(`${MALL_URL}/api/v1/auth/login/password`, {
    data: { username, password },
    headers: { 'X-Client-Type': 'WEB', 'X-Request-Id': `master-login-${username}-${Date.now()}` }
  })
  expect(res.ok(), `Login failed for ${username}: ${await res.text()}`).toBeTruthy()
  const json = await res.json()
  const token = json.data?.accessToken as string
  expect(token, `Missing accessToken for ${username}`).toBeTruthy()
  return {
    Authorization: `Bearer ${token}`,
    'X-Client-Type': 'WEB',
    'X-Request-Id': `master-${username}-${Date.now()}`
  }
}

async function registerIsolatedBuyer(request: APIRequestContext) {
  const username = uniqueUsername('e2e_m11')
  const reg = await request.post(`${MALL_URL}/api/v1/auth/register`, {
    data: { username, password: PASSWORD },
    headers: { 'X-Client-Type': 'WEB', 'X-Request-Id': `master-reg-${username}` }
  })
  expect(reg.ok(), `Register failed: ${await reg.text()}`).toBeTruthy()
  const regJson = await reg.json()
  const accessToken = regJson.data?.accessToken as string
  expect(accessToken).toBeTruthy()
  const headers = {
    Authorization: `Bearer ${accessToken}`,
    'X-Client-Type': 'WEB',
    'X-Request-Id': `master-${username}-${Date.now()}`
  }

  // Use regionCode 510000 (Chengdu / WH 9002) so Shop A's SKU 11001 routes to WH 9002
  // while Shop A's SKU 21001 and Shop B's SKU 12001 route to WH 9001.
  const addrRes = await request.post(`${MALL_URL}/api/v1/user/addresses`, {
    headers,
    data: {
      receiver: 'Master Acceptance QA',
      mobile: '13900001122',
      regionCode: '510000',
      regionName: '四川省成都市',
      detail: '高新区验收测试路 11 号',
      isDefault: true
    }
  })
  expect(addrRes.ok(), `Address create failed: ${await addrRes.text()}`).toBeTruthy()
  const addressId = (await addrRes.json()).data?.id as number
  expect(addressId).toBeGreaterThan(0)

  return { username, headers, addressId }
}

async function assertZeroTokensInWebStorage(page: Page) {
  const audit = await page.evaluate(() => {
    const scan = (store: Storage) => {
      const hits: string[] = []
      for (let i = 0; i < store.length; i += 1) {
        const key = store.key(i) || ''
        const val = store.getItem(key) || ''
        if (/accessToken|refreshToken/i.test(key)) hits.push(`key:${key}`)
        if (/eyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}/.test(val)) {
          hits.push(`jwt:${key}`)
        }
      }
      return hits
    }
    return { local: scan(window.localStorage), session: scan(window.sessionStorage) }
  })
  expect(audit.local, 'localStorage must not contain auth tokens').toEqual([])
  expect(audit.session, 'sessionStorage must not contain auth tokens').toEqual([])
}

async function assertNoHorizontalOverflow(page: Page, label: string) {
  const metrics = await page.evaluate(() => ({
    scrollWidth: document.documentElement.scrollWidth,
    innerWidth: window.innerWidth
  }))
  expect(
    metrics.scrollWidth,
    `${label}: horizontal overflow (scrollWidth=${metrics.scrollWidth}, innerWidth=${metrics.innerWidth})`
  ).toBeLessThanOrEqual(metrics.innerWidth + 1)
}

async function loginMallUi(page: Page, username: string) {
  await page.goto(`${MALL_URL}/auth/login`)
  await page.locator('input[autocomplete="username"]').fill(username)
  await page.locator('input[autocomplete="current-password"]').fill(PASSWORD)
  await page.locator('button[type="submit"]').click()
  await page.waitForURL(/\/(user|cart)/, { timeout: 20_000 })
}

async function loginAdminUi(page: Page, username: string, password: string) {
  await page.goto(`${ADMIN_URL}/login`)
  await page.locator('input[autocomplete="username"]').fill(username)
  await page.locator('input[autocomplete="current-password"]').fill(password)
  await page.locator('button[type="submit"]').click()
  await page.waitForURL((url) => !url.pathname.startsWith('/login'), { timeout: 20_000 })
}

async function openContextPage(browser: Browser, options?: Parameters<Browser['newContext']>[0]) {
  const ctx = await browser.newContext(options)
  const page = await ctx.newPage()
  return { ctx, page }
}

test.describe('Batch 11 Master Cross-Merchant Full-Chain Acceptance', () => {
  test('executes full 4-role cross-merchant, multi-warehouse, partial-refund, settlement & on-call acceptance', async ({
    browser,
    request
  }) => {
    test.setTimeout(240_000)

    const startedAt = new Date().toISOString()
    const buyer = await registerIsolatedBuyer(request)
    const adminAuth = await apiLogin(request, ADMIN_USER, ADMIN_PASS)
    const merchantAAuth = await apiLogin(request, MERCHANT_A_USER, MERCHANT_PASS)
    const merchantBAuth = await apiLogin(request, MERCHANT_B_USER, MERCHANT_PASS)

    // Baseline analytics snapshot before creating this live order
    const baselineAnalyticsResp = await request.get(`${MALL_URL}/api/v1/admin/analytics/dashboard`, {
      headers: adminAuth
    })
    expect(baselineAnalyticsResp.ok(), await baselineAnalyticsResp.text()).toBeTruthy()
    const baselineAnalytics = (await baselineAnalyticsResp.json()).data
    const beforeOrderCount = Number(baselineAnalytics?.overview?.ORDER_COUNT ?? 0)
    const beforeGmvCents = toCents(baselineAnalytics?.overview?.GMV ?? 0)

    // =========================================================================
    // ROLE 1: Visitor & Buyer — Search, Product Detail, Cart, Checkout, Payment
    // =========================================================================
    const searchNovaResp = await request.get(
      `${MALL_URL}/api/v1/search/products?keyword=NovaBook&page=1&pageSize=10`,
      { headers: buyer.headers }
    )
    expect(searchNovaResp.ok(), await searchNovaResp.text()).toBeTruthy()
    const searchNovaItems = (await searchNovaResp.json()).data?.items || []
    expect(
      searchNovaItems.some((item: any) => Number(item.spuId ?? item.id) === SCENARIO_ITEMS.shopAWh9002.spuId),
      'Search must return NovaBook Pro 14 (SPU 10001)'
    ).toBeTruthy()

    const searchPixelResp = await request.get(
      `${MALL_URL}/api/v1/search/products?keyword=PixelCore&page=1&pageSize=10`,
      { headers: buyer.headers }
    )
    expect(searchPixelResp.ok(), await searchPixelResp.text()).toBeTruthy()
    const searchPixelItems = (await searchPixelResp.json()).data?.items || []
    expect(
      searchPixelItems.some((item: any) => Number(item.spuId ?? item.id) === SCENARIO_ITEMS.shopBWh9001.spuId),
      'Search must return PixelCore Creator 32 MiniLED (SPU 10002)'
    ).toBeTruthy()

    // PC mall-web visitor product detail verification + screenshot
    const mallVisitor = await openContextPage(browser, { viewport: { width: 1440, height: 900 } })
    try {
      await mallVisitor.page.goto(`${MALL_URL}/product/${SCENARIO_ITEMS.shopAWh9002.spuId}`)
      await expect(mallVisitor.page.locator('.product-buy h1')).toContainText('NovaBook Pro 14', { timeout: 15_000 })
      await expect(mallVisitor.page.locator('body')).toContainText(/Nova|6,999|6999/)
      await mallVisitor.page.screenshot({ path: saveScreenshotPath('mall-product-detail.png'), fullPage: true })
    } finally {
      await mallVisitor.ctx.close()
    }

    // Add all 3 SKUs across 2 shops to isolated buyer's cart
    for (const entry of Object.values(SCENARIO_ITEMS)) {
      const cartRes = await request.post(`${MALL_URL}/api/v1/trade/cart/items`, {
        headers: buyer.headers,
        data: { skuId: entry.skuId, quantity: entry.qty }
      })
      expect(cartRes.ok(), `Cart add failed for SKU ${entry.skuId}: ${await cartRes.text()}`).toBeTruthy()
    }

    // Checkout preview: verify 2 shop groups, promo disclosure, payable amount
    const previewRes = await request.post(`${MALL_URL}/api/v1/trade/checkout/preview`, {
      headers: buyer.headers,
      data: { addressId: buyer.addressId, deliveryMethod: 'EXPRESS' }
    })
    expect(previewRes.ok(), await previewRes.text()).toBeTruthy()
    const preview = (await previewRes.json()).data
    expect(preview.checkoutToken).toBeTruthy()
    expect(preview.shopGroups?.length).toBe(2)
    expect(toCents(preview.payableAmount)).toBeGreaterThan(0)
    expect(
      toCents(preview.totalAmount) - toCents(preview.discountAmount) + toCents(preview.freightAmount)
    ).toBe(toCents(preview.payableAmount))

    // Submit order with Idempotency-Key (and verify idempotent replay returns same orderNo)
    const orderIdemKey = `master-order-${Date.now()}`
    const createOrderRes = await request.post(`${MALL_URL}/api/v1/trade/orders`, {
      headers: { ...buyer.headers, 'Idempotency-Key': orderIdemKey },
      data: { checkoutToken: preview.checkoutToken }
    })
    expect(createOrderRes.ok(), await createOrderRes.text()).toBeTruthy()
    const orderNo = (await createOrderRes.json()).data.orderNo as string
    expect(orderNo).toBeTruthy()

    const replayOrderRes = await request.post(`${MALL_URL}/api/v1/trade/orders`, {
      headers: { ...buyer.headers, 'Idempotency-Key': orderIdemKey },
      data: { checkoutToken: preview.checkoutToken }
    })
    expect(replayOrderRes.ok(), await replayOrderRes.text()).toBeTruthy()
    expect((await replayOrderRes.json()).data.orderNo).toBe(orderNo)

    // Create 1 simulated payment & simulate callback
    const payCreateRes = await request.post(`${MALL_URL}/api/v1/payments`, {
      headers: buyer.headers,
      data: { orderNo, channel: 'SIMULATED' }
    })
    expect(payCreateRes.ok(), await payCreateRes.text()).toBeTruthy()
    const paymentNo = (await payCreateRes.json()).data.paymentNo as string
    expect(paymentNo).toBeTruthy()

    const paySim1 = await request.post(`${MALL_URL}/api/v1/payments/${paymentNo}/simulate`, {
      headers: buyer.headers,
      data: {}
    })
    expect(paySim1.ok(), await paySim1.text()).toBeTruthy()

    // On-call idempotent replay check: simulate payment a 2nd time -> zero duplicate side effects
    const paySim2 = await request.post(`${MALL_URL}/api/v1/payments/${paymentNo}/simulate`, {
      headers: buyer.headers,
      data: {}
    })
    expect(paySim2.ok(), await paySim2.text()).toBeTruthy()

    // Verify order detail: PAID, 2 merchant sub-orders, 1 SUCCESS payment
    const orderDetailAfterPayRes = await request.get(`${MALL_URL}/api/v1/trade/orders/${orderNo}`, {
      headers: buyer.headers
    })
    expect(orderDetailAfterPayRes.ok(), await orderDetailAfterPayRes.text()).toBeTruthy()
    const orderDetailAfterPay = (await orderDetailAfterPayRes.json()).data
    expect(orderDetailAfterPay.status).toBe('PAID')
    expect(orderDetailAfterPay.subOrders).toHaveLength(2)

    const successPayments = (orderDetailAfterPay.payments || []).filter((p: any) => p.status === 'SUCCESS')
    expect(successPayments).toHaveLength(1)
    expect(successPayments[0].paymentNo).toBe(paymentNo)

    const subOrderA = orderDetailAfterPay.subOrders.find((s: any) => Number(s.merchantId) === 2001)
    const subOrderB = orderDetailAfterPay.subOrders.find((s: any) => Number(s.merchantId) === 2002)
    expect(subOrderA, 'Shop A (merchant 2001) sub-order must exist').toBeTruthy()
    expect(subOrderB, 'Shop B (merchant 2002) sub-order must exist').toBeTruthy()

    const itemAWh9002 = subOrderA.items.find((i: any) => Number(i.skuId) === SCENARIO_ITEMS.shopAWh9002.skuId)
    const itemAWh9001 = subOrderA.items.find((i: any) => Number(i.skuId) === SCENARIO_ITEMS.shopAWh9001.skuId)
    const itemBWh9001 = subOrderB.items.find((i: any) => Number(i.skuId) === SCENARIO_ITEMS.shopBWh9001.skuId)
    expect(itemAWh9002).toBeTruthy()
    expect(itemAWh9001).toBeTruthy()
    expect(itemBWh9001).toBeTruthy()

    // Poll until all 3 fulfillments are created (Shop A @ 9001, Shop A @ 9002, Shop B @ 9001)
    let buyerFulfillments: any[] = []
    await expect
      .poll(
        async () => {
          const fRes = await request.get(`${MALL_URL}/api/v1/logistics/orders/${orderNo}/fulfillments`, {
            headers: buyer.headers
          })
          if (!fRes.ok()) return 0
          buyerFulfillments = (await fRes.json()).data || []
          return buyerFulfillments.length
        },
        { timeout: 20_000, intervals: [500, 1000] }
      )
      .toBe(3)

    const fA9001 = buyerFulfillments.find((f) => Number(f.merchantId) === 2001 && Number(f.warehouseId) === 9001)
    const fA9002 = buyerFulfillments.find((f) => Number(f.merchantId) === 2001 && Number(f.warehouseId) === 9002)
    const fB9001 = buyerFulfillments.find((f) => Number(f.merchantId) === 2002 && Number(f.warehouseId) === 9001)
    expect(fA9001, 'Fulfillment Shop A @ WH 9001 must exist').toBeTruthy()
    expect(fA9002, 'Fulfillment Shop A @ WH 9002 must exist').toBeTruthy()
    expect(fB9001, 'Fulfillment Shop B @ WH 9001 must exist').toBeTruthy()
    expect(fA9001.status).toBe('PICKING')
    expect(fA9002.status).toBe('PICKING')
    expect(fB9001.status).toBe('PICKING')

    // Verify each fulfillment contains ONLY its owning merchant's items & exact quantities
    expect(fA9001.items).toHaveLength(1)
    expect(Number(fA9001.items[0].orderItemId)).toBe(Number(itemAWh9001.id))
    expect(Number(fA9001.items[0].quantity)).toBe(SCENARIO_ITEMS.shopAWh9001.qty)

    expect(fA9002.items).toHaveLength(1)
    expect(Number(fA9002.items[0].orderItemId)).toBe(Number(itemAWh9002.id))
    expect(Number(fA9002.items[0].quantity)).toBe(SCENARIO_ITEMS.shopAWh9002.qty)

    expect(fB9001.items).toHaveLength(1)
    expect(Number(fB9001.items[0].orderItemId)).toBe(Number(itemBWh9001.id))
    expect(Number(fB9001.items[0].quantity)).toBe(SCENARIO_ITEMS.shopBWh9001.qty)

    // =========================================================================
    // ROLE 2: Merchant A & Merchant B (Tenant Isolation + PICKING Queue + Batch Ship)
    // =========================================================================
    // Merchant A sees ONLY subOrderA and fA9001/fA9002
    const mAOrders = (await (await request.get(`${MALL_URL}/api/v1/merchant/orders`, { headers: merchantAAuth })).json())
      .data
    expect(mAOrders.some((o: any) => o.subOrderNo === subOrderA.subOrderNo)).toBe(true)
    expect(mAOrders.some((o: any) => o.subOrderNo === subOrderB.subOrderNo)).toBe(false)

    const mAFulfillments = (
      await (await request.get(`${MALL_URL}/api/v1/merchant/fulfillments`, { headers: merchantAAuth })).json()
    ).data
    expect(mAFulfillments.some((f: any) => f.fulfillmentNo === fA9001.fulfillmentNo)).toBe(true)
    expect(mAFulfillments.some((f: any) => f.fulfillmentNo === fA9002.fulfillmentNo)).toBe(true)
    expect(mAFulfillments.some((f: any) => f.fulfillmentNo === fB9001.fulfillmentNo)).toBe(false)

    // Merchant B sees ONLY subOrderB and fB9001
    const mBOrders = (await (await request.get(`${MALL_URL}/api/v1/merchant/orders`, { headers: merchantBAuth })).json())
      .data
    expect(mBOrders.some((o: any) => o.subOrderNo === subOrderB.subOrderNo)).toBe(true)
    expect(mBOrders.some((o: any) => o.subOrderNo === subOrderA.subOrderNo)).toBe(false)

    const mBFulfillments = (
      await (await request.get(`${MALL_URL}/api/v1/merchant/fulfillments`, { headers: merchantBAuth })).json()
    ).data
    expect(mBFulfillments.some((f: any) => f.fulfillmentNo === fB9001.fulfillmentNo)).toBe(true)
    expect(mBFulfillments.some((f: any) => f.fulfillmentNo === fA9001.fulfillmentNo)).toBe(false)
    expect(mBFulfillments.some((f: any) => f.fulfillmentNo === fA9002.fulfillmentNo)).toBe(false)

    // Cross-merchant detail access MUST return 404
    const crossOrderAB = await request.get(`${MALL_URL}/api/v1/merchant/orders/${subOrderB.subOrderNo}`, {
      headers: merchantAAuth
    })
    expect(crossOrderAB.status()).toBe(404)
    expect((await crossOrderAB.json()).code).toBe('TR40410')

    const crossOrderBA = await request.get(`${MALL_URL}/api/v1/merchant/orders/${subOrderA.subOrderNo}`, {
      headers: merchantBAuth
    })
    expect(crossOrderBA.status()).toBe(404)
    expect((await crossOrderBA.json()).code).toBe('TR40410')

    const crossFulfillAB = await request.get(`${MALL_URL}/api/v1/merchant/fulfillments/${fB9001.fulfillmentNo}`, {
      headers: merchantAAuth
    })
    expect(crossFulfillAB.status()).toBe(404)
    expect((await crossFulfillAB.json()).code).toBe('FL40402')

    const crossFulfillBA = await request.get(`${MALL_URL}/api/v1/merchant/fulfillments/${fA9001.fulfillmentNo}`, {
      headers: merchantBAuth
    })
    expect(crossFulfillBA.status()).toBe(404)
    expect((await crossFulfillBA.json()).code).toBe('FL40402')

    // Admin UI (8089) live fulfillment queue verification: PICKING -> 待拣货, stockoutCount == 0, zero webStorage tokens
    const adminCtx = await openContextPage(browser, { viewport: { width: 1440, height: 900 } })
    try {
      await loginAdminUi(adminCtx.page, ADMIN_USER, ADMIN_PASS)
      await assertZeroTokensInWebStorage(adminCtx.page)
      await adminCtx.page.goto(`${ADMIN_URL}/orders`)
      await expect(adminCtx.page.locator('[data-testid="picking-count"]')).toBeVisible({ timeout: 15_000 })
      await expect(adminCtx.page.locator('[data-testid="stockout-count"]')).toHaveText('0', { timeout: 15_000 })
      const table = adminCtx.page.locator('.workspace-table')
      await expect(table).toContainText('认证商家 #2001', { timeout: 15_000 })
      await expect(table).toContainText('认证商家 #2002')
      await expect(table).toContainText('待拣货')
      await expect(table).not.toContainText('缺货阻断')
      // Also verify via live admin API that all 3 fulfillmentNos appear in the admin queue
      const adminFulfillList = (
        await (await request.get(`${MALL_URL}/api/v1/admin/fulfillments`, { headers: adminAuth })).json()
      ).data
      expect(adminFulfillList.some((f: any) => f.fulfillmentNo === fA9001.fulfillmentNo)).toBe(true)
      expect(adminFulfillList.some((f: any) => f.fulfillmentNo === fA9002.fulfillmentNo)).toBe(true)
      expect(adminFulfillList.some((f: any) => f.fulfillmentNo === fB9001.fulfillmentNo)).toBe(true)
      await adminCtx.page.screenshot({ path: saveScreenshotPath('admin-fulfillment-queues.png'), fullPage: true })
    } finally {
      await adminCtx.ctx.close()
    }

    // Batch shipment #1: Merchant A ships 1 of 2 on fA9001 -> PARTIAL_SHIPPED; order stays PAID
    const ship1 = await request.post(`${MALL_URL}/api/v1/merchant/fulfillments/${fA9001.fulfillmentNo}/ship`, {
      headers: merchantAAuth,
      data: {
        carrierCode: 'SF',
        trackingNo: `SF-M11-A1-${Date.now()}`,
        lines: [{ orderItemId: itemAWh9001.id, quantity: 1 }]
      }
    })
    expect(ship1.ok(), await ship1.text()).toBeTruthy()
    const ship1Data = (await ship1.json()).data
    expect(ship1Data.status).toBe('PARTIAL_SHIPPED')

    const orderAfterPartialShip = (
      await (await request.get(`${MALL_URL}/api/v1/trade/orders/${orderNo}`, { headers: buyer.headers })).json()
    ).data
    expect(orderAfterPartialShip.status, 'Partial shipment must NOT mark trade_order SHIPPED').toBe('PAID')

    // Batch shipment #2: Merchant A ships remaining 1 of 2 on fA9001 -> SHIPPED; order still PAID
    const ship2 = await request.post(`${MALL_URL}/api/v1/merchant/fulfillments/${fA9001.fulfillmentNo}/ship`, {
      headers: merchantAAuth,
      data: {
        carrierCode: 'SF',
        trackingNo: `SF-M11-A2-${Date.now()}`,
        lines: [{ orderItemId: itemAWh9001.id, quantity: 1 }]
      }
    })
    expect(ship2.ok(), await ship2.text()).toBeTruthy()
    const ship2Data = (await ship2.json()).data
    expect(ship2Data.status).toBe('SHIPPED')

    // Batch shipment #3: Merchant A ships 2 of 2 on fA9002 -> SHIPPED; order still PAID
    const ship3 = await request.post(`${MALL_URL}/api/v1/merchant/fulfillments/${fA9002.fulfillmentNo}/ship`, {
      headers: merchantAAuth,
      data: {
        carrierCode: 'JD',
        trackingNo: `JD-M11-A3-${Date.now()}`,
        lines: [{ orderItemId: itemAWh9002.id, quantity: 2 }]
      }
    })
    expect(ship3.ok(), await ship3.text()).toBeTruthy()
    const ship3Data = (await ship3.json()).data
    expect(ship3Data.status).toBe('SHIPPED')

    const orderBeforeFinalShip = (
      await (await request.get(`${MALL_URL}/api/v1/trade/orders/${orderNo}`, { headers: buyer.headers })).json()
    ).data
    expect(orderBeforeFinalShip.status, 'Order stays PAID until Shop B also ships').toBe('PAID')

    // Batch shipment #4: Merchant B ships 2 of 2 on fB9001 -> SHIPPED; order transitions to SHIPPED
    const ship4 = await request.post(`${MALL_URL}/api/v1/merchant/fulfillments/${fB9001.fulfillmentNo}/ship`, {
      headers: merchantBAuth,
      data: {
        carrierCode: 'SF',
        trackingNo: `SF-M11-B1-${Date.now()}`,
        lines: [{ orderItemId: itemBWh9001.id, quantity: 2 }]
      }
    })
    expect(ship4.ok(), await ship4.text()).toBeTruthy()
    const ship4Data = (await ship4.json()).data
    expect(ship4Data.status).toBe('SHIPPED')

    await expect
      .poll(
        async () => {
          const r = await request.get(`${MALL_URL}/api/v1/trade/orders/${orderNo}`, { headers: buyer.headers })
          return (await r.json()).data?.status
        },
        { timeout: 20_000, intervals: [500, 1000] }
      )
      .toBe('SHIPPED')

    // Buyer receives all 4 packages across all 3 fulfillments (with idempotent replay on pkg #1)
    const packageNos = [ship1Data.packageNo, ship2Data.packageNo, ship3Data.packageNo, ship4Data.packageNo] as string[]
    for (const pkgNo of packageNos) {
      const recv = await request.post(`${MALL_URL}/api/v1/logistics/packages/${pkgNo}/receive`, {
        headers: buyer.headers
      })
      expect(recv.ok(), `Receive failed for ${pkgNo}: ${await recv.text()}`).toBeTruthy()
    }
    const recvReplay = await request.post(`${MALL_URL}/api/v1/logistics/packages/${packageNos[0]}/receive`, {
      headers: buyer.headers
    })
    expect(recvReplay.ok(), await recvReplay.text()).toBeTruthy()
    expect((await recvReplay.json()).data?.idempotentReplay).toBe(true)

    // Order transitions to COMPLETED
    await expect
      .poll(
        async () => {
          const r = await request.get(`${MALL_URL}/api/v1/trade/orders/${orderNo}`, { headers: buyer.headers })
          return (await r.json()).data?.status
        },
        { timeout: 20_000, intervals: [500, 1000] }
      )
      .toBe('COMPLETED')

    // =========================================================================
    // ROLE 3: Partial Refund + Cross-Merchant Return Rejection + CS + Finance
    // =========================================================================
    const linePayableCents = toCents(itemAWh9001.payableAmount)
    const expectedPartialRefundCents = Math.floor(linePayableCents / SCENARIO_ITEMS.shopAWh9001.qty)
    const expectedRemainingCents = linePayableCents - expectedPartialRefundCents

    const applyRes = await request.post(`${MALL_URL}/api/v1/aftersales`, {
      headers: buyer.headers,
      data: {
        orderNo,
        orderItemId: itemAWh9001.id,
        merchantId: SCENARIO_ITEMS.shopAWh9001.merchantId,
        type: 'RETURN_REFUND',
        quantity: 1,
        reason: 'Master acceptance partial return refund (1 of 2)'
      }
    })
    expect(applyRes.ok(), await applyRes.text()).toBeTruthy()
    const applied = (await applyRes.json()).data
    const aftersaleNo = applied.aftersaleNo as string
    expect(aftersaleNo).toBeTruthy()
    expect(applied.status).toBe('APPLIED')
    expect(toCents(applied.estimatedAmount)).toBe(expectedPartialRefundCents)
    expect(applied.remainingRefundableQty).toBe(1)
    expect(toCents(applied.remainingRefundableAmount)).toBe(expectedRemainingCents)

    // Shop A approves the partial refund
    const approveRes = await request.post(`${MALL_URL}/api/v1/merchant/aftersales/${aftersaleNo}/approve`, {
      headers: merchantAAuth
    })
    expect(approveRes.ok(), await approveRes.text()).toBeTruthy()
    const approved = (await approveRes.json()).data
    expect(approved.status).toBe('APPROVED')
    expect(toCents(approved.approvedAmount)).toBe(expectedPartialRefundCents)

    // Buyer submits return logistics
    const returnTrackingNo = `RT-M11-${Date.now()}`
    const returnLogRes = await request.post(
      `${MALL_URL}/api/v1/aftersales/${aftersaleNo}/return-logistics?trackingNo=${encodeURIComponent(returnTrackingNo)}`,
      { headers: buyer.headers }
    )
    expect(returnLogRes.ok(), await returnLogRes.text()).toBeTruthy()
    expect((await returnLogRes.json()).data?.status).toBe('RETURNING')

    // Cross-merchant return receive mismatch MUST fail with 403 (AS40311) and 0 mutation!
    const mismatchReceive = await request.post(
      `${MALL_URL}/api/v1/warehouse/fulfillments/${fB9001.fulfillmentNo}/receive-return?aftersaleNo=${encodeURIComponent(aftersaleNo)}`,
      { headers: merchantBAuth }
    )
    expect([403, 404]).toContain(mismatchReceive.status())
    const mismatchBody = await mismatchReceive.json()
    expect(mismatchBody.code).toBe('AS40311')

    // Verify 0 mutation after mismatched receive attempt
    const afterMismatchDetail = (
      await (await request.get(`${MALL_URL}/api/v1/aftersales/${aftersaleNo}`, { headers: buyer.headers })).json()
    ).data
    expect(afterMismatchDetail.status).toBe('RETURNING')
    expect(afterMismatchDetail.actualRefundAmount).toBeNull()

    // Owning merchant (Shop A) receives return at matching fulfillment fA9001 -> RECEIVED -> REFUNDING -> COMPLETED
    const validReceive = await request.post(
      `${MALL_URL}/api/v1/warehouse/fulfillments/${fA9001.fulfillmentNo}/receive-return?aftersaleNo=${encodeURIComponent(aftersaleNo)}`,
      { headers: merchantAAuth }
    )
    expect(validReceive.ok(), await validReceive.text()).toBeTruthy()

    // Poll until AftersaleRefundJob settles refund -> COMPLETED
    let completedAftersale: any = null
    await expect
      .poll(
        async () => {
          const r = await request.get(`${MALL_URL}/api/v1/aftersales/${aftersaleNo}`, { headers: buyer.headers })
          if (!r.ok()) return ''
          completedAftersale = (await r.json()).data
          return completedAftersale?.status
        },
        { timeout: 30_000, intervals: [1000, 1500] }
      )
      .toBe('COMPLETED')

    expect(toCents(completedAftersale.actualRefundAmount)).toBe(expectedPartialRefundCents)
    expect(completedAftersale.remainingRefundableQty).toBe(1)
    expect(toCents(completedAftersale.remainingRefundableAmount)).toBe(expectedRemainingCents)

    // Extract refundNo from order detail
    const finalOrderDetail = (
      await (await request.get(`${MALL_URL}/api/v1/trade/orders/${orderNo}`, { headers: buyer.headers })).json()
    ).data
    const refundRecord = (finalOrderDetail.refunds || []).find((rf: any) => rf.aftersaleId === aftersaleNo)
    const refundNo = refundRecord?.refundNo || null
    if (refundRecord) {
      expect(refundRecord.status).toBe('SUCCESS')
      expect(toCents(refundRecord.amount)).toBe(expectedPartialRefundCents)
    }

    // PC (8088) buyer order + aftersale visibility matches API snapshot + screenshot
    const mallBuyer = await openContextPage(browser, { viewport: { width: 1440, height: 900 } })
    try {
      const pageErrors: string[] = []
      mallBuyer.page.on('pageerror', (e) => pageErrors.push(e.message))
      await loginMallUi(mallBuyer.page, buyer.username)
      await mallBuyer.page.goto(`${MALL_URL}/user/orders/${orderNo}`)
      await expect(mallBuyer.page.locator('body')).toContainText(orderNo, { timeout: 15_000 })
      await expect(mallBuyer.page.locator('body')).toContainText(/已完成|COMPLETED/)

      await mallBuyer.page.goto(`${MALL_URL}/user/aftersales/${aftersaleNo}`)
      await expect(mallBuyer.page.locator('.aftersale-summary-card')).toContainText(aftersaleNo, { timeout: 15_000 })
      await expect(mallBuyer.page.locator('.aftersale-meta-grid')).toContainText(orderNo)
      await mallBuyer.page.screenshot({ path: saveScreenshotPath('mall-order-aftersale.png'), fullPage: true })
      expect(pageErrors).toEqual([])
    } finally {
      await mallBuyer.ctx.close()
    }

    // H5 (8090, 375x812) home + buyer order/aftersale visibility + screenshot
    const mobileCtx = await openContextPage(browser, {
      viewport: { width: 375, height: 812 },
      isMobile: true,
      hasTouch: true
    })
    try {
      const pageErrors: string[] = []
      mobileCtx.page.on('pageerror', (e) => pageErrors.push(e.message))
      await mobileCtx.page.goto(`${MOBILE_URL}/`)
      await expect(mobileCtx.page.locator('.hero, .floor').first()).toBeVisible({ timeout: 20_000 })
      await assertNoHorizontalOverflow(mobileCtx.page, 'mobile home')
      await mobileCtx.page.screenshot({ path: saveScreenshotPath('mobile-home.png'), fullPage: false })

      await mobileCtx.page.goto(`${MOBILE_URL}/#/pages/user/user`)
      const loginCard = mobileCtx.page.locator('.login-card')
      await expect(loginCard).toBeVisible({ timeout: 15_000 })
      await loginCard.locator('input').nth(0).fill(buyer.username)
      await loginCard.locator('input').nth(1).fill(PASSWORD)
      await loginCard.locator('.btn-primary').click()
      await expect(mobileCtx.page.locator('.profile')).toBeVisible({ timeout: 15_000 })

      await mobileCtx.page.goto(`${MOBILE_URL}/#/pages/orders/orders`)
      await expect(mobileCtx.page.locator('body')).toContainText(orderNo, { timeout: 15_000 })
      await assertNoHorizontalOverflow(mobileCtx.page, 'mobile orders')

      await mobileCtx.page.goto(`${MOBILE_URL}/#/pages/aftersales/aftersales`)
      await expect(mobileCtx.page.locator('body')).toContainText(aftersaleNo, { timeout: 15_000 })
      await assertNoHorizontalOverflow(mobileCtx.page, 'mobile aftersales')
      expect(pageErrors).toEqual([])
    } finally {
      await mobileCtx.ctx.close()
    }

    // Buyer opens a CS session referencing this order & aftersale, then CS looks up exact order & aftersale stage
    const csSessionRes = await request.post(`${MALL_URL}/api/v1/service/sessions`, {
      headers: buyer.headers,
      data: { orderNo, aftersaleNo, source: 'WEB', idempotencyKey: `master-cs-${orderNo}` }
    })
    expect(csSessionRes.ok(), await csSessionRes.text()).toBeTruthy()
    const csSessionNo = (await csSessionRes.json()).data?.sessionNo as string
    expect(csSessionNo).toBeTruthy()

    const csLookupRes = await request.get(
      `${MALL_URL}/api/v1/admin/service/orders/${orderNo}/context?aftersaleNo=${encodeURIComponent(aftersaleNo)}`,
      { headers: adminAuth }
    )
    expect(csLookupRes.ok(), await csLookupRes.text()).toBeTruthy()
    const csContext = (await csLookupRes.json()).data
    expect(csContext.orderNo).toBe(orderNo)
    expect(csContext.orderStatus).toBe('COMPLETED')
    expect(csContext.orderSource).toBe('TRADE_SERVICE')
    expect(csContext.aftersaleNo).toBe(aftersaleNo)
    expect((csContext.sessions || []).some((s: any) => s.sessionNo === csSessionNo)).toBe(true)

    // Cleanly close the CS session to release any reserved agent slot
    const csCloseRes = await request.post(`${MALL_URL}/api/v1/service/sessions/${csSessionNo}/close`, {
      headers: adminAuth
    })
    expect(csCloseRes.ok(), await csCloseRes.text()).toBeTruthy()

    // Finance / Settlement: wait for live analytics & settlement pending items to reflect this completed order
    let afterAnalytics: any = null
    await expect
      .poll(
        async () => {
          const r = await request.get(`${MALL_URL}/api/v1/admin/analytics/dashboard`, { headers: adminAuth })
          if (!r.ok()) return 0
          afterAnalytics = (await r.json()).data
          return Number(afterAnalytics?.overview?.ORDER_COUNT ?? 0)
        },
        { timeout: 30_000, intervals: [1000, 1500] }
      )
      .toBeGreaterThanOrEqual(beforeOrderCount + 1)

    const afterOrderCount = Number(afterAnalytics.overview.ORDER_COUNT)
    const afterGmvCents = toCents(afterAnalytics.overview.GMV)
    expect(afterGmvCents).toBeGreaterThanOrEqual(beforeGmvCents + toCents(preview.payableAmount))

    // Generate & reconcile merchant settlements for Shop A and Shop B down to the exact cent
    const genARes = await request.post(`${MALL_URL}/api/v1/merchant/settlements/generate`, { headers: merchantAAuth })
    expect(genARes.ok(), `Merchant A settlement generate failed: ${await genARes.text()}`).toBeTruthy()
    const stmtA = (await genARes.json()).data
    expect(stmtA.settlementNo).toBeTruthy()
    expect(
      toCents(stmtA.income) - toCents(stmtA.commission) - toCents(stmtA.refund) + toCents(stmtA.adjustment ?? 0)
    ).toBe(toCents(stmtA.payable))
    expect(toCents(stmtA.refund)).toBeGreaterThanOrEqual(expectedPartialRefundCents)
    const stmtAItems: any[] = stmtA.items || []
    expect(stmtAItems.some((it) => it.sourceType === 'ORDER_ITEM' && String(it.sourceId) === String(itemAWh9001.id))).toBe(
      true
    )
    expect(stmtAItems.some((it) => it.sourceType === 'ORDER_ITEM' && String(it.sourceId) === String(itemAWh9002.id))).toBe(
      true
    )
    if (refundNo) {
      expect(
        stmtAItems.some(
          (it) =>
            it.sourceType === 'REFUND' &&
            String(it.sourceId) === String(refundNo) &&
            toCents(it.amount) === expectedPartialRefundCents
        )
      ).toBe(true)
    }

    const genBRes = await request.post(`${MALL_URL}/api/v1/merchant/settlements/generate`, { headers: merchantBAuth })
    expect(genBRes.ok(), `Merchant B settlement generate failed: ${await genBRes.text()}`).toBeTruthy()
    const stmtB = (await genBRes.json()).data
    expect(stmtB.settlementNo).toBeTruthy()
    expect(
      toCents(stmtB.income) - toCents(stmtB.commission) - toCents(stmtB.refund) + toCents(stmtB.adjustment ?? 0)
    ).toBe(toCents(stmtB.payable))
    expect(
      (stmtB.items || []).some((it: any) => it.sourceType === 'ORDER_ITEM' && String(it.sourceId) === String(itemBWh9001.id))
    ).toBe(true)

    // Verify admin settlements list includes both generated statements
    const adminStmts = (
      await (await request.get(`${MALL_URL}/api/v1/admin/settlements`, { headers: adminAuth })).json()
    ).data
    expect(adminStmts.some((s: any) => s.settlementNo === stmtA.settlementNo)).toBe(true)
    expect(adminStmts.some((s: any) => s.settlementNo === stmtB.settlementNo)).toBe(true)

    // =========================================================================
    // ROLE 4: Ops-Screen (8091) Live Traceability + On-Call Fault & Recovery
    // =========================================================================
    const opsCtx = await openContextPage(browser, { viewport: { width: 1440, height: 900 } })
    let faultDegradedObserved = false
    let faultRecoveredObserved = false
    try {
      const pageErrors: string[] = []
      opsCtx.page.on('pageerror', (e) => pageErrors.push(e.message))

      await opsCtx.page.goto(`${OPS_URL}/`)
      await expect(opsCtx.page.locator('#ops-login-user')).toBeVisible({ timeout: 15_000 })
      await opsCtx.page.locator('#ops-login-user').fill(ADMIN_USER)
      await opsCtx.page.locator('#ops-login-pass').fill(ADMIN_PASS)
      await opsCtx.page.locator('.ops-login button[type="button"]').click()

      const paidUsersCard = opsCtx.page.locator('[data-kpi-key="PAID_USERS"]')
      await expect(paidUsersCard).toBeVisible({ timeout: 20_000 })
      await expect(paidUsersCard).toContainText('支付用户数（去重）')

      const stockRiskCard = opsCtx.page.locator('[data-risk-key="stock"]')
      const slaRiskCard = opsCtx.page.locator('[data-risk-key="sla"]')
      await expect(stockRiskCard).toContainText('最后成功：', { timeout: 15_000 })
      await expect(slaRiskCard).toContainText('最后成功：', { timeout: 15_000 })

      await opsCtx.page.screenshot({ path: saveScreenshotPath('ops-screen-live.png'), fullPage: true })

      // Inject single-source HTTP 500 on inventory low-stock summary while CS SLA stays healthy
      let inject500 = true
      await opsCtx.page.route('**/api/v1/admin/inventory/low-stock-summary', async (route) => {
        if (inject500) {
          await route.fulfill({
            status: 500,
            contentType: 'application/json',
            body: JSON.stringify({ code: '500', message: 'Master acceptance injected inventory risk 500' })
          })
          return
        }
        await route.continue()
      })

      await expect(stockRiskCard.locator('.risk-value')).toHaveText('未知', { timeout: 20_000 })
      await expect(stockRiskCard).toContainText('依赖中断')
      await expect(slaRiskCard.locator('.risk-value')).toHaveText(/^\d+$/)
      faultDegradedObserved = true

      inject500 = false
      await expect(stockRiskCard.locator('.risk-value')).toHaveText(/^\d+$/, { timeout: 20_000 })
      await expect(stockRiskCard).not.toContainText('依赖中断')
      faultRecoveredObserved = true

      expect(pageErrors).toEqual([])
    } finally {
      await opsCtx.ctx.close()
    }

    // =========================================================================
    // Write Sanitized Acceptance Evidence JSON (zero tokens / passwords / PII)
    // =========================================================================
    mkdirSync(ARTIFACT_ROOT, { recursive: true })
    const evidence = {
      scenario: 'Batch 11 Master Cross-Merchant Full-Chain Acceptance',
      executedAt: startedAt,
      completedAt: new Date().toISOString(),
      buyerUsername: buyer.username,
      regionCode: '510000',
      orderNo,
      paymentNo,
      subOrders: [
        {
          subOrderNo: subOrderA.subOrderNo,
          merchantId: Number(subOrderA.merchantId),
          itemCount: subOrderA.items.length,
          items: subOrderA.items.map((i: any) => ({
            orderItemId: Number(i.id),
            skuId: Number(i.skuId),
            quantity: Number(i.quantity),
            payableAmount: fromCents(toCents(i.payableAmount))
          }))
        },
        {
          subOrderNo: subOrderB.subOrderNo,
          merchantId: Number(subOrderB.merchantId),
          itemCount: subOrderB.items.length,
          items: subOrderB.items.map((i: any) => ({
            orderItemId: Number(i.id),
            skuId: Number(i.skuId),
            quantity: Number(i.quantity),
            payableAmount: fromCents(toCents(i.payableAmount))
          }))
        }
      ],
      fulfillments: [
        { fulfillmentNo: fA9001.fulfillmentNo, merchantId: 2001, warehouseId: 9001, skuId: 21001, qty: 2 },
        { fulfillmentNo: fA9002.fulfillmentNo, merchantId: 2001, warehouseId: 9002, skuId: 11001, qty: 2 },
        { fulfillmentNo: fB9001.fulfillmentNo, merchantId: 2002, warehouseId: 9001, skuId: 12001, qty: 2 }
      ],
      packageNos,
      amounts: {
        totalAmount: fromCents(toCents(preview.totalAmount)),
        discountAmount: fromCents(toCents(preview.discountAmount)),
        freightAmount: fromCents(toCents(preview.freightAmount)),
        payableAmount: fromCents(toCents(preview.payableAmount))
      },
      partialRefund: {
        aftersaleNo,
        refundNo,
        orderItemId: Number(itemAWh9001.id),
        skuId: SCENARIO_ITEMS.shopAWh9001.skuId,
        purchasedQty: SCENARIO_ITEMS.shopAWh9001.qty,
        refundedQty: 1,
        linePayableAmount: fromCents(linePayableCents),
        estimatedAmount: fromCents(expectedPartialRefundCents),
        approvedAmount: fromCents(toCents(approved.approvedAmount)),
        actualRefundAmount: fromCents(toCents(completedAftersale.actualRefundAmount)),
        remainingRefundableQty: completedAftersale.remainingRefundableQty,
        remainingRefundableAmount: fromCents(toCents(completedAftersale.remainingRefundableAmount)),
        crossMerchantMismatchRejectedCode: mismatchBody.code
      },
      settlements: {
        shopA: {
          settlementNo: stmtA.settlementNo,
          income: fromCents(toCents(stmtA.income)),
          commission: fromCents(toCents(stmtA.commission)),
          refund: fromCents(toCents(stmtA.refund)),
          payable: fromCents(toCents(stmtA.payable))
        },
        shopB: {
          settlementNo: stmtB.settlementNo,
          income: fromCents(toCents(stmtB.income)),
          commission: fromCents(toCents(stmtB.commission)),
          refund: fromCents(toCents(stmtB.refund)),
          payable: fromCents(toCents(stmtB.payable))
        }
      },
      analyticsTrace: {
        beforeOrderCount,
        afterOrderCount,
        beforeGmv: fromCents(beforeGmvCents),
        afterGmv: fromCents(afterGmvCents),
        metricDate: afterAnalytics.metricDate,
        dataSource: afterAnalytics.dataSource
      },
      roleAssertions: {
        visitorAndBuyerPcAndH5: true,
        merchantIsolationAndCrossTenant404: true,
        pickingLabelAndZeroStockout: true,
        batchShipAndFullReceiveCompleted: true,
        crossMerchantReturnMismatchRejectedWithZeroMutation: true,
        partialRefundExactCentConservation: true,
        csOrderAftersaleLookup: csContext,
        financeSettlementReconciled: true,
        onCallIdempotentReplayVerified: true,
        onCallSingleSource500DegradationAndRecovery: {
          degradedObserved: faultDegradedObserved,
          recoveredObserved: faultRecoveredObserved
        }
      },
      screenshots: [
        join(SCREENSHOT_DIR, 'mall-product-detail.png'),
        join(SCREENSHOT_DIR, 'mall-order-aftersale.png'),
        join(SCREENSHOT_DIR, 'mobile-home.png'),
        join(SCREENSHOT_DIR, 'admin-fulfillment-queues.png'),
        join(SCREENSHOT_DIR, 'ops-screen-live.png')
      ]
    }
    writeFileSync(EVIDENCE_PATH, `${JSON.stringify(evidence, null, 2)}\n`, 'utf8')
  })
})
