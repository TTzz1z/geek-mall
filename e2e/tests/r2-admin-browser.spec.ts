import { brotliCompressSync } from 'node:zlib'
import { expect, test, type Page } from '@playwright/test'

const api = (data: unknown) => ({ json: { code: '0', data } })
const idempotencyKey = /^[0-9a-f-]{36}$/i

async function workspace(page: Page, role: 'SYSTEM_ADMIN' | 'MERCHANT') {
  await page.addInitScript(role => localStorage.setItem('geek.admin.principal', JSON.stringify({
    userId: 7, username: 'fixture', audience: 'BACKOFFICE',
    roles: [role], permissions: ['*'], merchantId: role === 'MERCHANT' ? 3002 : null
  })), role)
  await page.route('**/api/v1/**', route => route.fulfill(api([])))
}

test('cold login loads a small route and exposes visible focus with reduced motion', async ({ page }, testInfo) => {
  await page.emulateMedia({ reducedMotion: 'reduce' })
  // Playwright routes disable HTTP cache, so each initial asset is observed once.
  await page.route('**/api/v1/**', route => route.fulfill(api([])))
  const assets = new Map<string, Promise<Buffer>>()
  page.on('response', response => {
    const path = new URL(response.url()).pathname
    if (/^\/assets\/.*\.(js|css)$/.test(path) && response.ok()) assets.set(path, response.body())
  })
  await page.goto('/login')
  const user = page.locator('input[autocomplete="username"]')
  await expect(user).toBeVisible()
  for (let index = 0; index < 5 && !(await user.evaluate(el => el === document.activeElement)); index++) {
    await page.keyboard.press('Tab')
  }
  await expect(user).toBeFocused()
  expect(await user.evaluate(el => getComputedStyle(el).outlineStyle)).toBe('solid')
  expect(await user.evaluate(el => parseFloat(getComputedStyle(el).outlineWidth))).toBeGreaterThanOrEqual(2)
  await expect.poll(() => page.evaluate(() => document.getAnimations().some(
    animation => (animation.effect?.getComputedTiming().duration ?? 0) as number > 50
  ))).toBe(false)
  if (process.env.E2E_CHECK_ADMIN_BUNDLE === '1') {
    expect(assets.size).toBeGreaterThan(0)
    const bodies = await Promise.all(assets.values())
    const raw = bodies.reduce((sum, body) => sum + body.byteLength, 0)
    const brotli = bodies.reduce((sum, body) => sum + brotliCompressSync(body).byteLength, 0)
    await testInfo.attach('cold admin login JS and CSS', {
      body: JSON.stringify({ raw, brotli, paths: [...assets.keys()] }),
      contentType: 'application/json'
    })
    expect(brotli, 'initial Brotli bytes').toBeLessThanOrEqual(628_800)
  }
})

for (const role of ['SYSTEM_ADMIN', 'MERCHANT'] as const) {
  test(`${role} uses its own settlement endpoint and downloads the selected source and format`, async ({ page }) => {
    await workspace(page, role)
    const scope = role === 'MERCHANT' ? 'merchant' : 'admin'
    await page.route(`**/api/v1/${scope}/settlements`, route => route.fulfill(api([
      { settlementNo: 'ST42', income: 100, payable: 90, status: 'CONFIRMED', revision: 2, source: 'SEED' }
    ])))
    await page.route(`**/api/v1/${scope}/settlements/ST42/export?*`, async route => {
      const { searchParams } = new URL(route.request().url())
      expect(searchParams.get('format')).toBe('json')
      expect(searchParams.get('source')).toBe('SEED')
      expect(searchParams.get('revision')).toBe('2')
      await route.fulfill({ contentType: 'application/json', body: '{"settlementNo":"ST42"}' })
    })
    await page.goto('/settlements')
    const options = page.getByTestId('settlement-export')
    await expect(options.getByLabel('导出格式')).toHaveValue('csv')
    await expect(options.getByLabel('数据来源')).toHaveValue('LIVE')
    await options.getByLabel('导出格式').selectOption('json')
    await options.getByLabel('数据来源').selectOption('SEED')
    await expect(page.locator('.workspace-table')).toContainText('ST42')
    const downloadPromise = page.waitForEvent('download')
    await page.getByRole('button', { name: '下载', exact: true }).click()
    expect((await downloadPromise).suggestedFilename()).toBe('ST42-SEED.json')
  })
}

test('merchant inspection, repair and outbound actions advance the visible timeline', async ({ page }) => {
  await workspace(page, 'MERCHANT')
  let workflowStage = 'RECEIVED'
  const caseRow = () => ({ aftersaleNo: 'AS7', orderNo: 'T1', type: 'REPAIR', status: 'REPAIRING', workflowStage })
  await page.route('**/api/v1/merchant/aftersales', route => route.fulfill(api([caseRow()])))
  const actions: unknown[] = []
  await page.route('**/api/v1/merchant/aftersales/AS7/workflow-actions', async route => {
    expect(route.request().headers()['x-idempotency-key']).toMatch(idempotencyKey)
    actions.push(route.request().postDataJSON())
    workflowStage = ['REPAIR_IN_PROGRESS', 'REPAIR_READY', 'OUTBOUND_SHIPPED'][actions.length - 1]
    await route.fulfill(api(caseRow()))
  })
  await page.goto('/aftersales')
  await page.getByRole('button', { name: '查看详情' }).click()
  const timeline = page.getByTestId('aftersale-timeline')
  const action = timeline.getByLabel('处理方式')
  await expect(timeline).toContainText('等待验收')
  await action.selectOption('INSPECT_ACCEPT')
  await timeline.getByRole('button', { name: '提交处理' }).click()
  await expect(timeline).toContainText('维修中')
  await action.selectOption('REPAIR_SUCCEEDED')
  await timeline.getByRole('button', { name: '提交处理' }).click()
  await expect(timeline).toContainText('维修完成，待发出')
  await action.selectOption('SHIP_OUTBOUND')
  await timeline.getByLabel('承运商代码').fill('SF')
  await timeline.getByLabel('物流单号').fill('R123')
  await timeline.getByRole('button', { name: '提交处理' }).click()
  await expect(timeline).toContainText('等待买家确认')
  expect(actions).toEqual([
    { action: 'INSPECT_ACCEPT' }, { action: 'REPAIR_SUCCEEDED' },
    { action: 'SHIP_OUTBOUND', carrierCode: 'SF', trackingNo: 'R123' }
  ])
})

test('platform workspace shows conversion cohorts, invoice states and fulfillment counters on initial route visits', async ({ page }) => {
  await workspace(page, 'SYSTEM_ADMIN')
  await page.route('**/api/v1/admin/analytics/conversion?*', route => route.fulfill(api({
    asOf: '2026-12-09T10:00:00Z', dataSource: 'LIVE', rows: [
      { date: '2026-12-09', metricCode: 'AI_CONVERT_RATE', numerator: 1, denominator: 4, rate: 0.25, provisional: true },
      { date: '2026-12-09', metricCode: 'AB_PAID_CONVERT_RATE', experimentCode: 'HOME_HERO', variantCode: 'B', numerator: 0, denominator: 0, rate: null, provisional: false }
    ]
  })))
  await page.goto('/dashboard')
  const widgets = page.getByTestId('conversion-metric')
  await expect(widgets.filter({ hasText: 'AI 导购支付转化' })).toContainText('25%')
  await expect(widgets.filter({ hasText: 'AI 导购支付转化' })).toContainText('暂定')
  await expect(widgets.filter({ hasText: 'A/B 支付转化' })).toContainText('HOME_HERO / B')

  await page.route('**/api/v1/admin/invoices?*', route => route.fulfill(api({
    rows: [{ applicationNo: 'INV42', orderNo: 'T42', subOrderNo: 'S2', amount: '89.10', status: 'ADJUSTED' }],
    page: 1, size: 20, total: 1
  })))
  await page.goto('/invoices')
  await expect(page.getByTestId('invoice-suborder')).toHaveText('S2')
  await expect(page.locator('.workspace-table')).toContainText('已调整')
  await page.goto('/orders')
  await expect(page.getByTestId('picking-count')).toBeVisible()
  await expect(page.getByTestId('stockout-count')).toBeVisible()
})
