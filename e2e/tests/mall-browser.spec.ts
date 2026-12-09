import { test, expect, type APIRequestContext, type Page } from '@playwright/test'
import { screenshotPath, uniqueUsername } from './helpers'

const PASSWORD = process.env.E2E_PASSWORD || 'Geek@123'

interface RegisteredUser {
  username: string
  password: string
  accessToken: string
  headers: Record<string, string>
  addressId: number
}

async function registerIsolatedUser(request: APIRequestContext, prefix: string): Promise<RegisteredUser> {
  const username = uniqueUsername(prefix)
  const reg = await request.post('/api/v1/auth/register', {
    data: { username, password: PASSWORD },
    headers: { 'X-Client-Type': 'WEB', 'X-Request-Id': `pw-reg-${username}` }
  })
  expect(reg.ok(), await reg.text()).toBeTruthy()
  const regJson = await reg.json()
  const accessToken = regJson.data.accessToken as string
  expect(accessToken).toBeTruthy()

  const headers = {
    Authorization: `Bearer ${accessToken}`,
    'X-Client-Type': 'WEB',
    'X-Request-Id': `pw-${username}-${Date.now()}`
  }

  const addr = await request.post('/api/v1/user/addresses', {
    headers,
    data: {
      receiver: 'E2E Browser QA',
      mobile: '13900008899',
      regionCode: '310000',
      regionName: '上海市',
      detail: 'Playwright 验收路 100 号',
      isDefault: true
    }
  })
  expect(addr.ok(), await addr.text()).toBeTruthy()
  const addressId = (await addr.json()).data.id as number
  expect(addressId).toBeGreaterThan(0)

  return { username, password: PASSWORD, accessToken, headers, addressId }
}

async function findFirstSaleableProduct(request: APIRequestContext): Promise<{ spuId: number; skuId: number; title: string }> {
  const showcase = await request.get('/api/v1/products/showcase')
  expect(showcase.ok(), await showcase.text()).toBeTruthy()
  const data = (await showcase.json()).data
  const candidates: Array<{ id: number; title: string }> = []
  if (data?.hero?.id) candidates.push(data.hero)
  for (const floor of data?.floors || []) {
    for (const item of floor.items || []) {
      if (item?.id) candidates.push(item)
    }
  }
  for (const c of candidates) {
    const detailResp = await request.get(`/api/v1/products/spus/${c.id}`)
    if (!detailResp.ok()) continue
    const detail = (await detailResp.json()).data
    const sku = (detail?.skus || []).find(
      (s: any) => !s.status || s.status === 'ON_SALE' || s.status === 'ENABLED'
    )
    if (sku?.id) {
      return { spuId: detail.id, skuId: sku.id, title: detail.title }
    }
  }
  throw new Error('No saleable product found in showcase')
}

async function loginViaUi(page: Page, username: string, password: string) {
  await page.goto('/auth/login')
  await page.locator('input[autocomplete="username"]').fill(username)
  await page.locator('input[autocomplete="current-password"]').fill(password)
  await page.locator('button[type="submit"]').click()
  await page.waitForURL(/\/(user|cart)/, { timeout: 20_000 })
}

test.describe('mall-web real browser E2E', () => {
  test('buy-now checkout submits quantity 1 and preserves 2 units in cart after cancel', async ({ page, request }) => {
    const user = await registerIsolatedUser(request, 'e2e_bn')
    const product = await findFirstSaleableProduct(request)

    // Pre-seed isolated user's cart with 2 units of the target SKU
    const addCart = await request.post('/api/v1/trade/cart/items', {
      headers: user.headers,
      data: { skuId: product.skuId, quantity: 2 }
    })
    expect(addCart.ok(), await addCart.text()).toBeTruthy()

    await loginViaUi(page, user.username, user.password)

    // Verify cart shows 2 units of the SKU
    await page.goto('/cart')
    const cartRow = page.locator('.cart-row').filter({ hasText: `SKU ${product.skuId}` })
    await expect(cartRow).toBeVisible({ timeout: 15_000 })
    await expect(cartRow.locator('.quantity-stepper span')).toHaveText('2')

    // Open product detail -> click "立即购买" (default quantity 1)
    await page.goto(`/product/${product.spuId}`)
    await expect(page.locator('.product-buy h1')).toBeVisible({ timeout: 15_000 })
    await expect(page.locator('.product-qty-row .quantity-stepper span')).toHaveText('1')
    await page.getByRole('button', { name: '立即购买' }).click()

    // Verify checkout preview shows quantity 1 (direct buy-now)
    await page.waitForURL(/\/checkout\?.*mode=buyNow/, { timeout: 15_000 })
    const checkoutItem = page.locator('.checkout-item').first()
    await expect(checkoutItem).toBeVisible({ timeout: 15_000 })
    await expect(checkoutItem).toContainText('× 1')

    const submitBtn = page.locator('.checkout-summary button', { hasText: '提交订单' })
    await expect(submitBtn).toBeEnabled({ timeout: 15_000 })
    await submitBtn.click()

    // Wait for redirect to cashier page and extract orderNo
    await page.waitForURL(/\/cashier\/[^/]+/, { timeout: 20_000 })
    const cashierUrl = page.url()
    const orderNo = cashierUrl.split('/cashier/')[1]?.split(/[?#]/)[0]
    expect(orderNo).toBeTruthy()

    // Navigate to order detail and cancel the order
    await page.goto(`/user/orders/${orderNo}`)
    await expect(page.locator('body')).toContainText(orderNo!, { timeout: 15_000 })
    page.once('dialog', (dialog) => dialog.accept())
    await page.getByRole('button', { name: '取消订单' }).click()
    await expect(page.locator('body')).toContainText(/已取消|CANCELLED/, { timeout: 15_000 })

    // Verify cart STILL has 2 units of the SKU
    await page.goto('/cart')
    const cartRowAfter = page.locator('.cart-row').filter({ hasText: `SKU ${product.skuId}` })
    await expect(cartRowAfter).toBeVisible({ timeout: 15_000 })
    await expect(cartRowAfter.locator('.quantity-stepper span')).toHaveText('2')

    await page.screenshot({ path: screenshotPath('mall-buynow-cart-preserved.png'), fullPage: true })
  })

  test('out-of-order checkout requote disables submit while requoting and latest quote wins', async ({ page, request }) => {
    const user = await registerIsolatedUser(request, 'e2e_rq')
    const product = await findFirstSaleableProduct(request)

    await loginViaUi(page, user.username, user.password)

    let previewCallCount = 0
    let releaseStalePreview: (() => void) | null = null
    const stalePreviewReady = new Promise<void>((resolve) => {
      releaseStalePreview = resolve
    })
    let staleRequestArrived: (() => void) | null = null
    const waitStaleRequestArrived = new Promise<void>((resolve) => {
      staleRequestArrived = resolve
    })

    let submittedCheckoutToken: string | null = null

    await page.route('**/api/v1/trade/checkout/preview', async (route) => {
      previewCallCount += 1
      const callIndex = previewCallCount
      const postData = route.request().postDataJSON() || {}

      const buildMockPreview = (token: string, payable: number) => ({
        code: '0',
        message: 'OK',
        data: {
          checkoutToken: token,
          totalAmount: payable,
          discountAmount: 0,
          freightAmount: 0,
          payableAmount: payable,
          promotionLines: [],
          shopGroups: [
            {
              shopId: 1,
              shopName: 'GEEK SELECT 自营旗舰店',
              items: [
                {
                  skuId: product.skuId,
                  skuCode: `SKU-${product.skuId}`,
                  title: product.title,
                  coverUrl: '',
                  quantity: 1,
                  payableAmount: payable
                }
              ],
              warehousePlans: []
            }
          ]
        }
      })

      if (callIndex === 1) {
        // Initial quote succeeds quickly
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify(buildMockPreview('tok-initial-0', 5999.0))
        })
        return
      }

      if (callIndex === 2) {
        // Stale requote (points=10) is delayed until AFTER call #3 finishes
        staleRequestArrived?.()
        await stalePreviewReady
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify(buildMockPreview(`tok-stale-1-pts-${postData.pointsToUse ?? 0}`, 9999.11))
        })
        return
      }

      // Call #3 (points=20) returns immediately and must win
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify(buildMockPreview(`tok-latest-2-pts-${postData.pointsToUse ?? 0}`, 4888.22))
      })
    })

    await page.route('**/api/v1/trade/orders', async (route) => {
      if (route.request().method() === 'POST') {
        const body = route.request().postDataJSON() || {}
        submittedCheckoutToken = body.checkoutToken ?? null
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            code: '0',
            message: 'OK',
            data: { orderNo: `E2E_MOCK_${Date.now()}` }
          })
        })
        return
      }
      await route.continue()
    })

    try {
      await page.goto(`/checkout?mode=buyNow&skuId=${product.skuId}&quantity=1`)
      const summaryStrong = page.locator('.checkout-summary strong')
      await expect(summaryStrong).toContainText('5,999', { timeout: 15_000 })

      const submitBtn = page.locator('.checkout-summary button[type="button"]')
      await expect(submitBtn).toBeEnabled()

      // Trigger call #2 (slow/stale) by changing points to 10 and blurring (native change event)
      const pointsInput = page.locator('#checkout-points')
      await pointsInput.fill('10')
      await pointsInput.blur()
      await waitStaleRequestArrived

      // While requoting, submit button MUST be disabled and stale token cleared
      await expect(submitBtn).toBeDisabled()
      await expect(submitBtn).toContainText('正在试算')

      // Trigger call #3 (fast/latest) while call #2 is still in flight
      await pointsInput.fill('20')
      await pointsInput.blur()

      // Latest quote (#3) resolves and displays 4,888.22
      await expect(summaryStrong).toContainText('4,888.22', { timeout: 10_000 })
      await expect(submitBtn).toBeEnabled()

      // Now release the stale out-of-order response (#2)
      releaseStalePreview?.()
      await page.waitForTimeout(500)

      // Latest quote MUST still win (never overwritten by stale 9,999.11)
      await expect(summaryStrong).toContainText('4,888.22')
      await expect(summaryStrong).not.toContainText('9,999.11')

      await page.screenshot({ path: screenshotPath('mall-checkout-requote-guard.png'), fullPage: true })

      // Submit order and assert latest checkoutToken is sent
      await submitBtn.click()
      await expect.poll(() => submittedCheckoutToken, { timeout: 10_000 }).toBe('tok-latest-2-pts-20')
    } finally {
      releaseStalePreview?.()
      await page.unrouteAll({ behavior: 'ignoreErrors' })
    }
  })

  test('aftersale list and detail render native table with zero console errors or el-table warnings', async ({ page, request }) => {
    const user = await registerIsolatedUser(request, 'e2e_as')
    const product = await findFirstSaleableProduct(request)

    // Create a real paid order + real aftersale for this isolated user
    const preview = await request.post('/api/v1/trade/checkout/preview', {
      headers: user.headers,
      data: {
        addressId: user.addressId,
        deliveryMethod: 'EXPRESS',
        source: 'BUY_NOW',
        directItem: { skuId: product.skuId, quantity: 1 }
      }
    })
    expect(preview.ok(), await preview.text()).toBeTruthy()
    const checkoutToken = (await preview.json()).data.checkoutToken as string

    const orderResp = await request.post('/api/v1/trade/orders', {
      headers: { ...user.headers, 'Idempotency-Key': `pw-as-${Date.now()}` },
      data: { checkoutToken }
    })
    expect(orderResp.ok(), await orderResp.text()).toBeTruthy()
    const orderNo = (await orderResp.json()).data.orderNo as string

    const payResp = await request.post('/api/v1/payments', {
      headers: user.headers,
      data: { orderNo, channel: 'SIMULATED' }
    })
    expect(payResp.ok(), await payResp.text()).toBeTruthy()
    const paymentNo = (await payResp.json()).data.paymentNo as string

    const simResp = await request.post(`/api/v1/payments/${paymentNo}/simulate`, {
      headers: user.headers,
      data: {}
    })
    expect(simResp.ok(), await simResp.text()).toBeTruthy()

    const detailResp = await request.get(`/api/v1/trade/orders/${orderNo}`, { headers: user.headers })
    expect(detailResp.ok(), await detailResp.text()).toBeTruthy()
    const orderDetail = (await detailResp.json()).data
    const subOrder = orderDetail.subOrders?.[0]
    const orderItem = subOrder?.items?.[0]

    const applyResp = await request.post('/api/v1/aftersales', {
      headers: user.headers,
      data: {
        orderNo,
        orderItemId: orderItem.id,
        merchantId: subOrder.merchantId,
        type: 'RETURN_REFUND',
        quantity: 1,
        reason: 'Browser E2E native table verification'
      }
    })
    expect(applyResp.ok(), await applyResp.text()).toBeTruthy()
    const aftersaleNo = (await applyResp.json()).data.aftersaleNo as string
    expect(aftersaleNo).toBeTruthy()

    const consoleErrors: string[] = []
    const elTableWarnings: string[] = []
    const pageErrors: string[] = []

    page.on('console', (msg) => {
      const text = msg.text()
      if (msg.type() === 'error') {
        consoleErrors.push(text)
      }
      if (/el-table|Failed to resolve component/i.test(text)) {
        elTableWarnings.push(text)
      }
    })
    page.on('pageerror', (err) => {
      pageErrors.push(err.message)
    })

    await loginViaUi(page, user.username, user.password)

    await page.goto('/user/aftersales')
    const nativeTable = page.locator('table.mall-table')
    await expect(nativeTable).toBeVisible({ timeout: 15_000 })
    await expect(nativeTable.locator('thead th')).toHaveCount(7)
    const aftersaleLink = nativeTable.locator('tbody a', { hasText: aftersaleNo })
    await expect(aftersaleLink).toBeVisible()

    await page.screenshot({ path: screenshotPath('mall-aftersale-native-table.png'), fullPage: true })

    // Open aftersale detail page and verify clean render
    await aftersaleLink.click()
    await page.waitForURL(new RegExp(`/user/aftersales/${aftersaleNo}`), { timeout: 15_000 })
    await expect(page.locator('.aftersale-summary-card')).toContainText(aftersaleNo)
    await expect(page.locator('.aftersale-meta-grid')).toContainText(orderNo)

    expect(pageErrors, `Unexpected page errors: ${pageErrors.join('; ')}`).toEqual([])
    expect(consoleErrors, `Unexpected console errors: ${consoleErrors.join('; ')}`).toEqual([])
    expect(elTableWarnings, `Unexpected el-table/unresolved warnings: ${elTableWarnings.join('; ')}`).toEqual([])
  })
})
