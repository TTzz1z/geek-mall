import { expect, test, type Page } from '@playwright/test'

const api = (data: unknown) => ({ json: { code: '0', data } })
const sessionHeader = 'x-analytics-session-id'
const sessionPattern = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i

async function signedIn(page: Page) {
  await page.addInitScript(() => localStorage.setItem('geek.accessToken', 'r2-browser-fixture'))
  await page.route('**/api/v1/**', route => route.fulfill(api([])))
}

test('only posts an actual CMS variant after 1 second of continuous rendered visibility', async ({ page }) => {
  await page.emulateMedia({ reducedMotion: 'reduce' })
  await page.route('**/api/v1/**', route => route.fulfill(api([])))
  await page.route('**/api/v1/cms/pages/HOME', route => route.fulfill(api({
    versionNo: 2, blocks: [{ type: 'HERO', title: '首页主视觉' }]
  })))
  let assignmentSession: string | undefined
  let attempts = 0
  await page.route('**/api/v1/marketing/ab/HOME_HERO', async route => {
    assignmentSession = route.request().headers()[sessionHeader]
    await route.fulfill(api({
      assigned: true, experimentCode: 'HOME_HERO', variantCode: 'B', assignmentId: 'A-42',
      pageCode: 'HOME', pageVersion: '2', exposureToken: 'receipt-42',
      config: { heroTitle: '极客观测站 · 周末编辑精选', cta: '发现周末精选' }
    }))
  })
  await page.route('**/api/v1/marketing/ab/HOME_HERO/exposures', async route => {
    attempts++
    expect(route.request().postDataJSON()).toEqual({ exposureToken: 'receipt-42' })
    expect(route.request().headers()[sessionHeader]).toBe(assignmentSession)
    await route.fulfill(api({ exposureId: 'ex-42' }))
  })
  await page.addInitScript(() => {
    const style = document.createElement('style')
    style.id = 'hold-r2-variant'
    style.textContent = '[data-testid="ab-variant"]{visibility:hidden!important}'
    document.addEventListener('DOMContentLoaded', () => document.head.append(style), { once: true })
  })
  await page.goto('/')
  const variant = page.locator('[data-testid="ab-variant"][data-experiment-code="HOME_HERO"][data-variant-code="B"][data-assignment-id="A-42"]')
  await expect(variant.getByRole('heading', { name: '极客观测站 · 周末编辑精选', includeHidden: true })).toHaveCount(1)
  expect(assignmentSession).toMatch(sessionPattern)
  await expect(variant).toBeHidden()
  await page.waitForTimeout(1_100)
  expect(attempts).toBe(0)
  await variant.evaluate(el => { (el as HTMLElement).style.transform = 'translateY(75vh)' })
  await page.locator('#hold-r2-variant').evaluate(el => el.remove())
  await expect(variant.getByRole('link', { name: '发现周末精选' })).toBeVisible()
  await page.waitForTimeout(1_100)
  expect(attempts).toBe(0)
  await variant.evaluate(el => { (el as HTMLElement).style.transform = '' })
  await page.waitForTimeout(400)
  expect(attempts).toBe(0)
  await variant.evaluate(el => { (el as HTMLElement).style.opacity = '0' })
  await page.waitForTimeout(750)
  expect(attempts).toBe(0)
  await variant.evaluate(el => { (el as HTMLElement).style.opacity = '' })
  await page.waitForTimeout(400)
  expect(attempts).toBe(0)
  await expect.poll(() => attempts).toBe(1)
})

test('service chat rotates one-use tickets, catches up, and deduplicates REST and live messages', async ({ page }) => {
  await signedIn(page)
  const messagesUrl = '**/api/v1/service/sessions/SS42/messages*'
  const tickets: string[] = []
  const socketTickets: string[] = []
  const after: Array<string | null> = []
  const messages = [{ messageId: '1', content: '第一条消息', senderType: 'AGENT', sentAt: '2026-12-09T00:00:00Z' }]
  await page.route('**/api/v1/service/sessions', route => route.fulfill(api({ sessionNo: 'SS42', status: 'ACTIVE' })))
  await page.route('**/api/v1/service/ws-ticket', async route => {
    expect(route.request().postDataJSON()).toEqual({ sessionNo: 'SS42' })
    const ticket = `ticket-${tickets.length + 1}`
    tickets.push(ticket)
    await route.fulfill(api({ ticket, wsPath: '/ws/service/chat' }))
  })
  let disconnect: (() => void) | undefined
  await page.routeWebSocket('**/ws/service/chat?ticket=*', ws => {
    const ticket = new URL(ws.url()).searchParams.get('ticket') || ''
    socketTickets.push(ticket)
    if (ticket === 'ticket-1') disconnect = () => ws.close()
    if (ticket === 'ticket-2') {
      ws.send(JSON.stringify({ type: 'MESSAGE', sessionNo: 'SS42', message: messages[1] }))
    }
  })
  await page.route(messagesUrl, async route => {
    if (route.request().method() === 'POST') {
      expect(route.request().headers()['x-idempotency-key']).toMatch(sessionPattern)
      expect(route.request().postDataJSON()).toEqual({ content: '已收到，谢谢' })
      messages.push({ messageId: '3', content: '已收到，谢谢', senderType: 'USER', sentAt: '2026-12-09T00:00:02Z' })
      await route.fulfill(api({ messageId: '3' }))
      return
    }
    const cursor = new URL(route.request().url()).searchParams.get('afterMessageId')
    after.push(cursor)
    await route.fulfill(api(messages.filter(message => !cursor || Number(message.messageId) > Number(cursor))))
  })
  await page.goto('/service')
  const chat = page.getByTestId('service-chat')
  await chat.getByRole('button', { name: '开始客服会话' }).click()
  await expect(chat.getByTestId('service-message')).toHaveCount(1)
  await expect(chat.getByRole('status')).toContainText('已连接')
  messages.push({ messageId: '2', content: '离线期间的消息', senderType: 'AGENT', sentAt: '2026-12-09T00:00:01Z' })
  disconnect?.()
  await expect(chat.locator('[data-message-id="2"]')).toHaveCount(1)
  expect(tickets).toEqual(['ticket-1', 'ticket-2'])
  expect(socketTickets).toEqual(tickets)
  expect(after).toContain('1')
  await chat.getByRole('textbox', { name: '客服消息' }).fill('已收到，谢谢')
  await chat.getByRole('button', { name: '发送消息' }).click()
  await expect(chat.locator('[data-message-id="3"]')).toHaveText(/已收到，谢谢/)
  await expect(chat.getByTestId('service-message')).toHaveCount(3)
})

test('buyer confirms outbound aftersale and invoices an eligible suborder without a client amount', async ({ page }) => {
  await signedIn(page)
  let workflowStage = 'OUTBOUND_SHIPPED'
  const detail = () => ({ aftersaleNo: 'AS42', orderNo: 'T42', type: 'REPAIR', status: 'REPAIRING', workflowStage, logs: [] })
  await page.route('**/api/v1/aftersales/AS42', route => route.fulfill(api(detail())))
  await page.route('**/api/v1/aftersales/AS42/confirm-receipt', async route => {
    expect(route.request().headers()['x-idempotency-key']).toMatch(sessionPattern)
    workflowStage = 'COMPLETED'
    await route.fulfill(api(detail()))
  })
  await page.goto('/user/aftersales/AS42')
  await expect(page.getByTestId('aftersale-timeline')).toContainText('已寄出')
  await page.getByRole('button', { name: '确认收到售后商品' }).click()
  await expect(page.getByTestId('aftersale-timeline')).toContainText('已完成')

  let applied = false
  await page.route('**/api/v1/user/invoices/titles', route => route.fulfill(api([{ titleId: 7, title: '个人抬头' }])))
  await page.route('**/api/v1/user/invoices/eligibility?orderNo=T42', route => route.fulfill(api([
    { subOrderNo: 'S1', eligible: false, reason: '已有发票' }, { subOrderNo: 'S2', eligible: true, eligibleAmount: '80.50' }
  ])))
  await page.route('**/api/v1/user/invoices', async route => {
    if (route.request().method() === 'POST') {
      expect(route.request().postDataJSON()).toEqual({ orderNo: 'T42', subOrderNo: 'S2', titleId: 7 })
      expect(route.request().headers()['x-idempotency-key']).toMatch(sessionPattern)
      applied = true
    }
    const invoice = { applicationNo: 'INV7', orderNo: 'T42', subOrderNo: 'S2', amount: '80.50', status: 'ISSUED' }
    await route.fulfill(api(route.request().method() === 'POST' ? invoice : applied ? [invoice] : []))
  })
  await page.goto('/user/invoices')
  await page.getByRole('textbox', { name: '订单号' }).fill('T42')
  await page.getByRole('button', { name: '查询可开票子订单' }).click()
  await expect(page.getByTestId('invoice-suborder')).toHaveValue('S2')
  await page.getByRole('button', { name: '提交开票' }).click()
  await expect(page.getByText('INV7')).toBeVisible()
  await expect(page.getByText(/S2 · ¥80.50 · 已开具/)).toBeVisible()
})

test('personalized search is opt-in, pages on the same query session and clears preferences', async ({ page }) => {
  await signedIn(page)
  const ordinary: string[] = []
  const personalized: unknown[] = []
  let cleared = false
  await page.route('**/api/v1/products/categories/tree', route => route.fulfill(api([{ id: 1, name: '小型外设' }])))
  await page.route('**/api/v1/search/products?*', route => {
    ordinary.push(new URL(route.request().url()).searchParams.get('sort') || '')
    return route.fulfill(api({ items: [], page: 1, pageSize: 20, total: 0, hasNext: false }))
  })
  await page.route('**/api/v1/search/personalized', route => {
    const input = route.request().postDataJSON()
    personalized.push(input)
    const item = { id: input.page, title: `偏好商品 ${input.page}`, subtitle: '按分类排序', minPrice: 7.5 }
    return route.fulfill(api({ items: [item], page: input.page, pageSize: 20, total: 21, hasNext: input.page === 1, querySessionToken: 'search-42' }))
  })
  await page.route('**/api/v1/search/personalization', route => {
    expect(route.request().method()).toBe('DELETE')
    cleared = true
    return route.fulfill(api(null))
  })
  await page.goto('/search?keyword=键盘')
  await expect(page.getByText('暂时没有匹配商品')).toBeVisible()
  expect(personalized).toHaveLength(0)
  await page.getByRole('checkbox', { name: '使用个性化排序' }).check()
  await expect(page.getByRole('link', { name: /偏好商品 1/ })).toBeVisible()
  await page.getByLabel('偏好分类').selectOption('1')
  await page.getByRole('button', { name: '应用分类偏好' }).click()
  await expect.poll(() => personalized.at(-1)).toMatchObject({ preferredCategoryIds: [1], keyword: '键盘' })
  await page.getByRole('button', { name: '下一页' }).click()
  await expect(page.getByRole('link', { name: /偏好商品 2/ })).toBeVisible()
  expect(personalized.at(-1)).toEqual({ page: 2, querySessionToken: 'search-42' })
  await page.locator('#search-sort').selectOption('sales')
  await expect.poll(() => ordinary.at(-1)).toBe('sales')
  await page.getByRole('button', { name: '清除分类偏好' }).click()
  await expect(page.getByRole('checkbox', { name: '使用个性化排序' })).not.toBeChecked()
  expect(cleared).toBe(true)
})
