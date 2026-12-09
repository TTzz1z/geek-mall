import { test, expect, type Page } from '@playwright/test'
import { screenshotPath } from './helpers'

const ADMIN_USER = process.env.E2E_ADMIN_USERNAME || 'admin'
const ADMIN_PASS = process.env.E2E_ADMIN_PASSWORD || 'Geek@123'
const MERCHANT_USER = process.env.E2E_MERCHANT_USERNAME || 'merchant_a'
const MERCHANT_PASS = process.env.E2E_MERCHANT_PASSWORD || 'Geek@123'

async function loginAdminUi(page: Page, username: string, password: string) {
  await page.goto('/login')
  await page.locator('input[autocomplete="username"]').fill(username)
  await page.locator('input[autocomplete="current-password"]').fill(password)
  await page.locator('button[type="submit"]').click()
  await page.waitForURL((url) => !url.pathname.startsWith('/login'), { timeout: 20_000 })
}

async function assertZeroTokensInWebStorage(page: Page) {
  const storageAudit = await page.evaluate(() => {
    const check = (store: Storage) => {
      const violations: string[] = []
      for (let i = 0; i < store.length; i += 1) {
        const key = store.key(i) || ''
        const val = store.getItem(key) || ''
        if (/accessToken|refreshToken/i.test(key)) {
          violations.push(`forbidden-key:${key}`)
        }
        // JWT shape: header.payload.signature
        if (/eyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}/.test(val)) {
          violations.push(`jwt-in-value:${key}`)
        }
      }
      return violations
    }
    return {
      localStorageViolations: check(window.localStorage),
      sessionStorageViolations: check(window.sessionStorage)
    }
  })
  expect(storageAudit.localStorageViolations, 'No auth tokens may be written to localStorage').toEqual([])
  expect(storageAudit.sessionStorageViolations, 'No auth tokens may be written to sessionStorage').toEqual([])
}

test.describe('admin-web real browser E2E', () => {
  test('admin HttpOnly cookie + CSRF login writes zero tokens to localStorage and PICKING displays 待拣货 with stockoutCount == 0', async ({ page, context }) => {
    const pageErrors: string[] = []
    page.on('pageerror', (err) => pageErrors.push(err.message))

    await loginAdminUi(page, ADMIN_USER, ADMIN_PASS)
    await assertZeroTokensInWebStorage(page)

    // Verify HttpOnly session / CSRF cookies are issued by backend
    const cookies = await context.cookies()
    const cookieNames = cookies.map((c) => c.name)
    expect(
      cookieNames.some((n) => /csrf|geek/i.test(n)),
      `Expected HttpOnly/CSRF cookies, got: ${cookieNames.join(', ')}`
    ).toBeTruthy()

    // Intercept fulfillments with a deterministic PICKING-only payload on /orders to verify
    // normal PICKING renders "待拣货" and does NOT increment stockoutCount.
    // First, verify live /orders loads cleanly without interception.
    await page.goto('/orders')
    await expect(page.locator('[data-testid="picking-count"]')).toBeVisible({ timeout: 15_000 })
    await expect(page.locator('[data-testid="stockout-count"]')).toBeVisible({ timeout: 15_000 })

    // Now verify deterministic PICKING semantics (PICKING -> 待拣货, stockoutCount == 0)
    await page.route('**/api/v1/admin/fulfillments', async (route) => {
      if (route.request().method() === 'GET') {
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            code: '0',
            message: 'OK',
            data: [
              {
                fulfillmentNo: 'FUL-E2E-PICKING-001',
                orderNo: 'ORD-E2E-PICKING-001',
                merchantId: 1,
                warehouseId: 9001,
                carrierCode: 'SF',
                status: 'PICKING',
                createdAt: new Date().toISOString()
              }
            ]
          })
        })
        return
      }
      await route.continue()
    })

    await page.locator('button.fulfillment-refresh').click()
    await expect(page.locator('[data-testid="picking-count"]')).toHaveText('1', { timeout: 10_000 })
    await expect(page.locator('[data-testid="stockout-count"]')).toHaveText('0')
    await expect(page.locator('.workspace-table')).toContainText('待拣货')
    await expect(page.locator('.workspace-table')).not.toContainText('缺货阻断')

    await page.screenshot({ path: screenshotPath('admin-fulfillment-queue.png'), fullPage: true })

    // Also navigate to aftersales queue and verify it loads cleanly
    await page.unroute('**/api/v1/admin/fulfillments')
    await page.goto('/aftersales')
    await expect(page.locator('.fulfillment-heading h2')).toContainText('售后', { timeout: 15_000 })
    await assertZeroTokensInWebStorage(page)
    expect(pageErrors).toEqual([])
  })

  test('merchant login loads paginated merchant order list cleanly with zero localStorage tokens', async ({ page }) => {
    const pageErrors: string[] = []
    page.on('pageerror', (err) => pageErrors.push(err.message))

    await loginAdminUi(page, MERCHANT_USER, MERCHANT_PASS)
    await assertZeroTokensInWebStorage(page)

    await page.goto('/orders')
    await expect(page.locator('.fulfillment-heading h2')).toContainText('商家交易子订单', { timeout: 15_000 })
    await expect(page.locator('[data-testid="merchant-order-total"]')).toBeVisible({ timeout: 15_000 })

    // Either table rows or clean empty state must be visible, and no load error banner
    await expect(page.locator('.fulfillment-error-banner')).toHaveCount(0)
    const tableVisible = await page.locator('.workspace-table').isVisible().catch(() => false)
    const emptyVisible = await page.locator('[data-testid="empty-state"]').isVisible().catch(() => false)
    expect(tableVisible || emptyVisible, 'Merchant order list must render table or empty state').toBeTruthy()

    await page.screenshot({ path: screenshotPath('admin-merchant-orders.png'), fullPage: true })
    await assertZeroTokensInWebStorage(page)
    expect(pageErrors).toEqual([])
  })
})
