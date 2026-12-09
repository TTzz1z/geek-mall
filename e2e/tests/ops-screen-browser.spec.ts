import { test, expect } from '@playwright/test'
import { screenshotPath } from './helpers'

const ADMIN_USER = process.env.E2E_ADMIN_USERNAME || 'admin'
const ADMIN_PASS = process.env.E2E_ADMIN_PASSWORD || 'Geek@123'

test.describe('ops-screen real browser E2E', () => {
  test('verifies 支付用户数（去重） label, inventory risk 500 isolation with last-success timestamp, and 200 recovery', async ({ page }) => {
    const pageErrors: string[] = []
    page.on('pageerror', (err) => pageErrors.push(err.message))

    await page.goto('/')

    // Login via ops-screen admin login form
    await expect(page.locator('#ops-login-user')).toBeVisible({ timeout: 15_000 })
    await page.locator('#ops-login-user').fill(ADMIN_USER)
    await page.locator('#ops-login-pass').fill(ADMIN_PASS)
    await page.locator('.ops-login button[type="button"]').click()

    // Wait for dashboard KPIs and both independent risk cards to succeed initially
    const paidUsersCard = page.locator('[data-kpi-key="PAID_USERS"]')
    await expect(paidUsersCard).toBeVisible({ timeout: 20_000 })
    await expect(paidUsersCard).toContainText('支付用户数（去重）')

    const bodyText = await page.locator('body').innerText()
    expect(bodyText).not.toContain('当前活跃用户')

    const stockRiskCard = page.locator('[data-risk-key="stock"]')
    const slaRiskCard = page.locator('[data-risk-key="sla"]')

    // Wait for initial healthy load of both risk endpoints
    await expect(stockRiskCard).toContainText('最后成功：', { timeout: 15_000 })
    await expect(stockRiskCard.locator('.risk-value')).toHaveText(/^\d+$/)
    await expect(slaRiskCard).toContainText('最后成功：', { timeout: 15_000 })
    await expect(slaRiskCard.locator('.risk-value')).toHaveText(/^\d+$/)

    // Intercept inventory risk endpoint with HTTP 500 while keeping CS SLA healthy
    let inject500 = true
    await page.route('**/api/v1/admin/inventory/low-stock-summary', async (route) => {
      if (inject500) {
        await route.fulfill({
          status: 500,
          contentType: 'application/json',
          body: JSON.stringify({ code: '500', message: 'Injected inventory risk 500' })
        })
        return
      }
      await route.continue()
    })

    // Wait for next 10s polling cycle to pick up the 500 failure
    await expect(stockRiskCard.locator('.risk-value')).toHaveText('未知', { timeout: 20_000 })
    await expect(stockRiskCard).toContainText('依赖中断')
    await expect(stockRiskCard).toContainText('最后成功：')
    await expect(stockRiskCard).not.toContainText('暂无成功记录')

    // CS SLA card MUST continue rendering normally without degradation
    await expect(slaRiskCard.locator('.risk-value')).toHaveText(/^\d+$/)
    await expect(slaRiskCard).not.toContainText('未知')
    await expect(slaRiskCard).not.toContainText('依赖中断')

    await page.screenshot({ path: screenshotPath('ops-screen-degraded-500.png'), fullPage: true })

    // Restore 200 and verify automatic recovery on the next polling cycle
    inject500 = false
    await expect(stockRiskCard.locator('.risk-value')).toHaveText(/^\d+$/, { timeout: 20_000 })
    await expect(stockRiskCard).not.toContainText('依赖中断')
    await expect(stockRiskCard).toContainText('最后成功：')

    await page.screenshot({ path: screenshotPath('ops-screen-recovered.png'), fullPage: true })
    expect(pageErrors).toEqual([])
  })
})
