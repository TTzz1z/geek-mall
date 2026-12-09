import { test, expect, type Page } from '@playwright/test'
import { screenshotPath } from './helpers'

const E2E_USER = process.env.E2E_USERNAME || 'e2e_tester'
const E2E_PASS = process.env.E2E_PASSWORD || 'Geek@123'

async function assertNoHorizontalOverflow(page: Page, contextLabel: string) {
  const metrics = await page.evaluate(() => ({
    scrollWidth: document.documentElement.scrollWidth,
    innerWidth: window.innerWidth
  }))
  expect(
    metrics.scrollWidth,
    `${contextLabel}: horizontal overflow detected (scrollWidth=${metrics.scrollWidth}, innerWidth=${metrics.innerWidth})`
  ).toBeLessThanOrEqual(metrics.innerWidth + 1)
}

test.describe('mobile-uniapp real browser E2E (375x812)', () => {
  test('home first-two-screen sections have 0 duplicate SKUs/products and no horizontal overflow', async ({ page }) => {
    const pageErrors: string[] = []
    page.on('pageerror', (err) => pageErrors.push(err.message))

    await page.goto('/')
    await expect(page.locator('.hero, .floor').first()).toBeVisible({ timeout: 20_000 })
    await page.waitForTimeout(500)

    const items = await page.evaluate(() => {
      const seen: Array<{ section: string; title: string }> = []
      const heroTitle = document.querySelector('.hero .title')?.textContent?.trim()
      if (heroTitle) seen.push({ section: 'hero', title: heroTitle })

      const floors = Array.from(document.querySelectorAll('.floor')).slice(0, 2)
      for (const floor of floors) {
        const code = floor.getAttribute('data-floor-code') || 'floor'
        const cards = floor.querySelectorAll('.rail-item .item-title')
        for (const card of cards) {
          const title = card.textContent?.trim() || ''
          if (title) seen.push({ section: code, title })
        }
      }
      return seen
    })

    expect(items.length, 'Home first-two-screen showcase must render products').toBeGreaterThan(0)
    const titles = items.map((i) => i.title)
    const uniqueTitles = new Set(titles)
    expect(
      uniqueTitles.size,
      `Duplicate products found in first two screens: ${JSON.stringify(items)}`
    ).toBe(titles.length)

    await assertNoHorizontalOverflow(page, 'mobile home')
    await page.screenshot({ path: screenshotPath('mobile-home-375.png'), fullPage: false })
    expect(pageErrors).toEqual([])
  })

  test('product and checkout narrow-viewport CTAs are reachable with no horizontal overflow', async ({ page }) => {
    const pageErrors: string[] = []
    page.on('pageerror', (err) => pageErrors.push(err.message))

    // Login first on user page so we can reach checkout cleanly
    await page.goto('/#/pages/user/user')
    const loginCard = page.locator('.login-card')
    if (await loginCard.isVisible({ timeout: 5_000 }).catch(() => false)) {
      await page.locator('.login-card input').nth(0).fill(E2E_USER)
      await page.locator('.login-card input').nth(1).fill(E2E_PASS)
      await page.locator('.login-card .btn-primary').click()
      await expect(page.locator('.profile')).toBeVisible({ timeout: 15_000 })
    }

    // Open home and navigate to the hero or first product
    await page.goto('/')
    const firstProduct = page.locator('.hero, .rail-item').first()
    await expect(firstProduct).toBeVisible({ timeout: 15_000 })
    await firstProduct.click()

    // Product detail page at 375x812
    const stickyBar = page.locator('.sticky-cta-bar')
    await expect(stickyBar).toBeVisible({ timeout: 15_000 })
    const buyNowBtn = stickyBar.locator('.bar-btn.primary')
    await expect(buyNowBtn).toBeVisible()

    const buyNowBox = await buyNowBtn.boundingBox()
    expect(buyNowBox).not.toBeNull()
    expect(buyNowBox!.x).toBeGreaterThanOrEqual(0)
    expect(buyNowBox!.x + buyNowBox!.width).toBeLessThanOrEqual(376)
    expect(buyNowBox!.y + buyNowBox!.height).toBeLessThanOrEqual(813)
    await assertNoHorizontalOverflow(page, 'mobile product detail')

    // Click 立即购买 to navigate to mobile checkout
    await buyNowBtn.click()
    await page.waitForURL(/pages\/checkout\/checkout/, { timeout: 15_000 })
    await expect(page.locator('body')).toContainText(/提交订单|结算|确认/, { timeout: 15_000 })

    // Verify checkout submit CTA is reachable inside 375x812 viewport
    const submitCta = page.locator('.submit-bar .submit-btn, .checkout-footer button, .btn-primary').last()
    await expect(submitCta).toBeVisible({ timeout: 15_000 })
    const submitBox = await submitCta.boundingBox()
    expect(submitBox).not.toBeNull()
    expect(submitBox!.x).toBeGreaterThanOrEqual(0)
    expect(submitBox!.x + submitBox!.width).toBeLessThanOrEqual(376)

    await assertNoHorizontalOverflow(page, 'mobile checkout')
    await page.screenshot({ path: screenshotPath('mobile-checkout-375.png'), fullPage: false })
    expect(pageErrors).toEqual([])
  })

  test('mobile AI assistant page renders non-dead-end controls cleanly at 375x812', async ({ page }) => {
    const pageErrors: string[] = []
    page.on('pageerror', (err) => pageErrors.push(err.message))

    await page.goto('/#/pages/ai/ai')
    await expect(page.locator('.ai-page')).toBeVisible({ timeout: 15_000 })

    // Quick navigation links (non-dead-end escapes)
    await expect(page.locator('.quick-nav', { hasText: '我的订单' })).toBeVisible()
    await expect(page.locator('.quick-nav', { hasText: '售后服务' })).toBeVisible()
    await expect(page.locator('.quick-nav', { hasText: '首页精选' })).toBeVisible()

    // Quick prompt chips
    const promptCount = await page.locator('.prompt-chip').count()
    expect(promptCount).toBeGreaterThanOrEqual(3)

    // Composer input and send button
    const composerInput = page.locator('.composer-input')
    const composerSend = page.locator('.composer-send')
    await expect(composerInput).toBeVisible()
    await expect(composerSend).toBeVisible()

    const sendBox = await composerSend.boundingBox()
    expect(sendBox).not.toBeNull()
    expect(sendBox!.x + sendBox!.width).toBeLessThanOrEqual(376)

    await assertNoHorizontalOverflow(page, 'mobile AI assistant')
    await page.screenshot({ path: screenshotPath('mobile-ai-375.png'), fullPage: false })
    expect(pageErrors).toEqual([])
  })
})
