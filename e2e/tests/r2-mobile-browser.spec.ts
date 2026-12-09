import { expect, test } from '@playwright/test'

test('H5 invoices and aftersale remain within 375px with reduced motion', async ({ page }) => {
  await page.setViewportSize({ width: 375, height: 812 })
  await page.emulateMedia({ reducedMotion: 'reduce' })
  await page.addInitScript(() => localStorage.setItem('geek.mobile.accessToken', 'r2-browser-fixture'))
  await page.route('**/api/v1/**', route => route.fulfill({ json: { code: '0', data: [] } }))
  await page.route('**/api/v1/user/invoices', route => route.fulfill({ json: { code: '0', data: [
    { applicationNo: 'DEMO-INVOICE-123456789012345678901234567890', subOrderNo: 'SUBORDER-LONG-00000000000000000000000001', amount: 7, status: 'VOIDED' }
  ] } }))
  const overflows = () => page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth)
  await page.goto('/#/pages/invoices/invoices')
  await expect(page.getByTestId('invoice-suborder')).toContainText('已作废')
  expect(await overflows()).toBe(false)
  expect(await page.evaluate(() => matchMedia('(prefers-reduced-motion: reduce)').matches)).toBe(true)

  const claim = { aftersaleNo: 'AS42', orderNo: 'T42', type: 'REPAIR', status: 'REPAIRING', workflowStage: 'OUTBOUND_SHIPPED' }
  let completed = false
  await page.route('**/api/v1/aftersales', route => route.fulfill({ json: { code: '0', data: [claim] } }))
  await page.route('**/api/v1/aftersales/AS42', route => route.fulfill({ json: { code: '0', data: claim } }))
  await page.route('**/api/v1/aftersales/AS42/confirm-receipt', route => {
    expect(route.request().headers()['x-idempotency-key']).toBeTruthy()
    completed = true
    return route.fulfill({ json: { code: '0', data: { ...claim, workflowStage: 'COMPLETED' } } })
  })
  await page.goto('/#/pages/aftersales/aftersales')
  await page.getByText('详情与操作', { exact: false }).click()
  await expect(page.getByTestId('aftersale-timeline')).toContainText('等待买家确认')
  await page.getByText('确认收到售后商品', { exact: true }).click()
  await expect.poll(() => completed).toBe(true)
  expect(await overflows()).toBe(false)
})
