import { expect, test } from '@playwright/test'

test('wallboard fits 1920px, keeps keyboard focus visible and stops decorative motion', async ({ page }) => {
  await page.setViewportSize({ width: 1920, height: 1080 })
  await page.emulateMedia({ reducedMotion: 'reduce' })
  await page.addInitScript(() => localStorage.setItem('geek.ops.accessToken', 'wallboard-fixture'))
  const api = (data: unknown) => ({ json: { code: '0', data } })
  await page.route('**/api/v1/**', route => route.fulfill(api([])))
  await page.route('**/api/v1/admin/analytics/dashboard', route => route.fulfill(api({
    overview: { PAID_USERS: 12, ORDER_COUNT: 18, GMV: 2400 },
    categories: [], dataSource: 'LIVE', updatedAt: '2026-12-09T00:00:00Z'
  })))
  await page.route('**/api/v1/admin/inventory/low-stock-summary', route => route.fulfill(api({ lowStockSkuCount: 3 })))
  await page.route('**/api/v1/admin/service/sla-breach-summary', route => route.fulfill(api({ slaBreachCount: 1 })))
  await page.goto('/')
  await expect(page.locator('[data-kpi-key="PAID_USERS"]')).toContainText('12')
  await expect(page.locator('[data-risk-key="stock"] .risk-value')).toHaveText('3')
  await expect(page.locator('[data-risk-key="sla"] .risk-value')).toHaveText('1')
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(1920)
  await page.keyboard.press('Tab')
  await expect(page.locator('.ops-range')).toBeFocused()
  expect(await page.locator('.ops-range').evaluate(el => getComputedStyle(el).outlineStyle)).toBe('solid')
  expect(await page.locator('.ops-dot').evaluate(el => getComputedStyle(el).animationName)).toBe('none')
})
