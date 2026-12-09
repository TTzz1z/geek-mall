import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import AbTestView from './AbTestView.vue'

const requestMock = vi.fn()
const msgErrorMock = vi.fn()
const msgSuccessMock = vi.fn()

vi.mock('../api', () => ({
  adminApi: {
    request: (...args: unknown[]) => requestMock(...args)
  }
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: {
      error: (...args: unknown[]) => msgErrorMock(...args),
      success: (...args: unknown[]) => msgSuccessMock(...args)
    }
  }
})

describe('AbTestView', () => {
  beforeEach(() => {
    requestMock.mockReset()
    msgErrorMock.mockReset()
    msgSuccessMock.mockReset()
  })

  it('displays traffic eligibility gating, exposure/conversion denominator, and attribution window', async () => {
    requestMock.mockResolvedValueOnce([
      {
        id: 94101,
        experimentCode: 'HOME_HERO',
        name: '首页主视觉实验',
        status: 'RUNNING',
        trafficPercent: 1,
        attributionWindowHours: 48,
        exposureDenominator: 'ASSIGNED_ELIGIBLE_USERS',
        conversionDenominator: 'ASSIGNED_ELIGIBLE_USERS',
        baselineWeight: 50,
        variantWeight: 50,
        assignmentCount: 20
      }
    ])

    const wrapper = mount(AbTestView, {
      global: {
        plugins: [ElementPlus]
      }
    })
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('HOME_HERO')
    expect(text).toContain('1%')
    expect(text).toContain('默认页')
    expect(text).toContain('48')
    expect(text).toContain('归因窗口')
    expect(text).toContain('曝光')
    expect(text).toContain('转化')
    expect(text).toContain('ASSIGNED_ELIGIBLE_USERS')
  })

  it('submits trafficPercent and attributionWindowHours when creating an experiment', async () => {
    requestMock
      .mockResolvedValueOnce([])
      .mockResolvedValueOnce({ experimentId: 1, experimentCode: 'EXP-NEW', status: 'RUNNING' })
      .mockResolvedValueOnce([])

    const wrapper = mount(AbTestView, {
      global: {
        plugins: [ElementPlus]
      }
    })
    await flushPromises()

    await wrapper.find('.ab-create').trigger('click')
    await flushPromises()

    const inputs = wrapper.findAll('input')
    await inputs[0].setValue('EXP-NEW')
    await inputs[1].setValue('新首页分流')

    const createBtn = wrapper.findAll('button').find(b => b.text().includes('创建并启动'))
    expect(createBtn).toBeDefined()
    await createBtn!.trigger('click')
    await flushPromises()

    const postCall = requestMock.mock.calls.find(c => c[0] === '/api/v1/admin/marketing/ab' && c[1]?.method === 'POST')
    expect(postCall).toBeDefined()
    const payload = JSON.parse(String(postCall![1].body))
    expect(payload.trafficPercent).toBe(100)
    expect(payload.attributionWindowHours).toBe(24)
  })

  it('shows explicit error state with retry when loading fails', async () => {
    requestMock.mockRejectedValueOnce(new Error('实验服务暂不可用'))

    const wrapper = mount(AbTestView, {
      global: {
        plugins: [ElementPlus]
      }
    })
    await flushPromises()

    expect(wrapper.text()).toContain('实验服务暂不可用')
    const retryBtn = wrapper.findAll('button').find(b => b.text().includes('重试'))
    expect(retryBtn).toBeDefined()
  })
})
