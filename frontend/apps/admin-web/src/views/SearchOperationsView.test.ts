import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import SearchOperationsView from './SearchOperationsView.vue'

const requestMock = vi.fn()
const msgSuccessMock = vi.fn()
const msgErrorMock = vi.fn()

vi.mock('../api', () => ({
  adminApi: {
    request: (...args: unknown[]) => requestMock(...args)
  }
}))

vi.mock('element-plus', () => ({
  ElMessage: {
    success: (...args: unknown[]) => msgSuccessMock(...args),
    error: (...args: unknown[]) => msgErrorMock(...args)
  }
}))

const elementStubs = {
  'el-button': {
    props: ['loading', 'type'],
    emits: ['click'],
    template: '<button @click="$emit(\'click\')"><slot /></button>'
  },
  'el-table': {
    props: ['data', 'emptyText'],
    template: '<div class="stub-table"><div v-if="!data || !data.length">{{ emptyText }}</div><div v-for="row in data" :key="row.id" class="stub-row">{{ JSON.stringify(row) }}</div><slot /></div>'
  },
  'el-table-column': {
    props: ['label'],
    template: '<div class="stub-col" :data-label="label"><slot :row="{}" /></div>'
  }
}

beforeEach(() => {
  requestMock.mockReset()
  msgSuccessMock.mockReset()
  msgErrorMock.mockReset()
})

afterEach(() => {
  vi.restoreAllMocks()
})

describe('SearchOperationsView (Historical Experiment #6 & reliability states)', () => {
  it('surfaces ID-set diff (missingCount, staleCount, deletedStaleCount) instead of misleading source - indexed = 0', async () => {
    requestMock.mockResolvedValue([
      {
        id: 1,
        startedAt: '2026-12-08T10:00:00Z',
        finishedAt: '2026-12-08T10:00:01Z',
        sourceCount: 1,
        indexedCount: 1,
        missingCount: 1,
        staleCount: 1,
        deletedStaleCount: 1,
        mismatchCount: 2,
        indexCount: 1,
        status: 'SUCCESS'
      }
    ])

    const wrapper = mount(SearchOperationsView, {
      global: {
        directives: { loading: () => {} },
        stubs: elementStubs
      }
    })
    await flushPromises()

    const text = wrapper.text()
    expect(text).not.toContain('完全一致')
    expect(text).toContain('缺失补建 1')
    expect(text).toContain('失效清理 1/1')
    expect(text).toContain('ID 集合差异')
    expect(text).toContain('2')
  })

  it('shows empty catalog / all off-sale state clearly when sourceCount is 0', async () => {
    requestMock.mockResolvedValue([
      {
        id: 2,
        startedAt: '2026-12-08T10:05:00Z',
        finishedAt: '2026-12-08T10:05:01Z',
        sourceCount: 0,
        indexedCount: 0,
        missingCount: 0,
        staleCount: 2,
        deletedStaleCount: 2,
        mismatchCount: 2,
        indexCount: 0,
        status: 'SUCCESS'
      }
    ])

    const wrapper = mount(SearchOperationsView, {
      global: {
        directives: { loading: () => {} },
        stubs: elementStubs
      }
    })
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('主库无在售商品')
    expect(text).toContain('失效清理 2/2')
  })

  it('shows explicit dependency-failure banner when reconciliation API fails', async () => {
    requestMock.mockRejectedValue(new Error('搜索服务连接超时'))

    const wrapper = mount(SearchOperationsView, {
      global: {
        directives: { loading: () => {} },
        stubs: elementStubs
      }
    })
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('依赖异常')
    expect(text).toContain('搜索服务连接超时')
    expect(msgErrorMock).toHaveBeenCalled()
  })
})
