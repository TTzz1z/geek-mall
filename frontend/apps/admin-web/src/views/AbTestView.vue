<script setup lang="ts">
import { ElButton } from 'element-plus/es/components/button/index'
import { ElDialog } from 'element-plus/es/components/dialog/index'
import { ElForm, ElFormItem } from 'element-plus/es/components/form/index'
import { ElInput } from 'element-plus/es/components/input/index'
import { ElInputNumber } from 'element-plus/es/components/input-number/index'
import { ElTable, ElTableColumn } from 'element-plus/es/components/table/index'
import { ElLoadingDirective as vLoading } from 'element-plus/es/components/loading/index'
import 'element-plus/es/components/button/style/css'
import 'element-plus/es/components/dialog/style/css'
import 'element-plus/es/components/form/style/css'
import 'element-plus/es/components/form-item/style/css'
import 'element-plus/es/components/input/style/css'
import 'element-plus/es/components/input-number/style/css'
import 'element-plus/es/components/loading/style/css'
import 'element-plus/es/components/message/style/css'
import 'element-plus/es/components/table/style/css'
import 'element-plus/es/components/table-column/style/css'
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { PhArrowsClockwise as ArrowsClockwise, PhPlus as Plus } from '@phosphor-icons/vue'
import { adminApi } from '../api'
import { statusTone } from '../status'

const DEFAULT_DENOMINATOR = 'ASSIGNED_ELIGIBLE_USERS'

const rows = ref<any[]>([])
const loading = ref(false)
const errorMsg = ref('')
const dialog = ref(false)
const form = reactive({
  experimentCode: '',
  name: '',
  trafficPercent: 100,
  attributionWindowHours: 24,
  variantA: 50,
  variantB: 50
})

async function load() {
  loading.value = true
  errorMsg.value = ''
  try {
    rows.value = await adminApi.request('/api/v1/admin/marketing/ab')
  } catch (e) {
    const msg = e instanceof Error ? e.message : '加载失败'
    errorMsg.value = msg
    ElMessage.error(msg)
    rows.value = []
  } finally {
    loading.value = false
  }
}

function split(row: any) {
  const a = Math.max(0, Number(row.baselineWeight ?? 50))
  const b = Math.max(0, Number(row.variantWeight ?? 50))
  const total = a + b || 100
  const baseline = Math.round((a / total) * 100)
  return { baseline, variant: 100 - baseline }
}

function trafficPercentOf(row: any) {
  const raw = Number(row.trafficPercent ?? 100)
  if (!Number.isFinite(raw)) return 100
  return Math.min(100, Math.max(0, Math.round(raw)))
}

function attributionHoursOf(row: any) {
  const raw = Number(row.attributionWindowHours ?? 24)
  return Number.isFinite(raw) && raw > 0 ? Math.round(raw) : 24
}

function denominatorLabel(row: any) {
  const exp = row.exposureDenominator || DEFAULT_DENOMINATOR
  const conv = row.conversionDenominator || DEFAULT_DENOMINATOR
  return exp === conv ? exp : `${exp} / ${conv}`
}

function fmtUsers(n: unknown) {
  const v = Number(n ?? 0)
  return Number.isFinite(v) ? v.toLocaleString('en-US') : '0'
}

async function create() {
  try {
    await adminApi.request('/api/v1/admin/marketing/ab', {
      method: 'POST',
      body: JSON.stringify({
        experimentCode: form.experimentCode,
        name: form.name,
        trafficPercent: form.trafficPercent,
        attributionWindowHours: form.attributionWindowHours,
        exposureDenominator: DEFAULT_DENOMINATOR,
        conversionDenominator: DEFAULT_DENOMINATOR,
        variants: [
          { code: 'A', weight: form.variantA, config: { label: '基准' } },
          { code: 'B', weight: form.variantB, config: { label: '变体' } }
        ]
      })
    })
    ElMessage.success('实验已创建')
    dialog.value = false
    form.experimentCode = ''
    form.name = ''
    form.trafficPercent = 100
    form.attributionWindowHours = 24
    form.variantA = 50
    form.variantB = 50
    await load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '创建失败')
  }
}

async function pause(code: string) {
  try {
    await adminApi.request(`/api/v1/admin/marketing/ab/${encodeURIComponent(code)}/pause`, { method: 'POST' })
    ElMessage.success('已暂停实验')
    await load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '暂停失败')
  }
}

onMounted(load)
</script>

<template>
  <section class="commerce-page ab-page" v-loading="loading">
    <header class="ab-heading">
      <h2>A/B 测试</h2>
      <el-button class="ab-refresh" @click="load">
        <ArrowsClockwise :size="15" weight="bold" />
        刷新数据
      </el-button>
    </header>

    <div class="ops-card ab-card">
      <header class="ab-card-head">
        <div>
          <p>EXPERIMENTATION</p>
          <h3>A/B 测试分流引擎</h3>
        </div>
        <el-button class="ab-create" @click="dialog = true">
          <Plus :size="15" weight="bold" />
          新建实验
        </el-button>
      </header>

      <div class="ab-rules-banner" role="note" aria-label="分流与统计口径说明">
        <div>
          <strong>总流量门控：</strong>
          <span>先按 (experimentId, visitorKey) 确定性哈希匹配总流量 %，仅命中访客进入 A/B 分组；未命中访客显式回落默认页（DEFAULT）。</span>
        </div>
        <div>
          <strong>曝光 / 转化口径：</strong>
          <span>曝光分母与转化分母统一为已分组合格访客（{{ DEFAULT_DENOMINATOR }}），排除默认页流量，并在归因窗口内统计转化。</span>
        </div>
      </div>

      <div v-if="errorMsg" class="ab-error" role="alert">
        <span>加载失败：{{ errorMsg }}</span>
        <el-button size="small" @click="load">重试</el-button>
      </div>

      <el-table v-else :data="rows" class="workspace-table ab-table" empty-text="暂无实验">
        <el-table-column label="实验标识" min-width="130">
          <template #default="{ row }">
            <span class="mono ab-code">{{ row.experimentCode }}</span>
          </template>
        </el-table-column>
        <el-table-column label="实验名称" min-width="160">
          <template #default="{ row }">
            <span class="ab-name">{{ row.name }}</span>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="110" align="center">
          <template #default="{ row }">
            <span class="status-badge" :class="`tone-${statusTone(row.status)}`">{{ row.status || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="总流量门控" min-width="150">
          <template #default="{ row }">
            <div class="ab-gate">
              <strong class="mono">{{ trafficPercentOf(row) }}%</strong>
              <small>进组 · {{ 100 - trafficPercentOf(row) }}% 默认页</small>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="组内分配 (基准 VS 变体)" min-width="190">
          <template #default="{ row }">
            <div class="ab-split">
              <span class="mono">{{ split(row).baseline }}%</span>
              <div class="ab-split-track" aria-hidden="true">
                <i class="is-base" :style="{ width: `${split(row).baseline}%` }" />
                <i class="is-variant" :style="{ width: `${split(row).variant}%` }" />
              </div>
              <span class="mono">{{ split(row).variant }}%</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="归因与口径" min-width="200">
          <template #default="{ row }">
            <div class="ab-attrib">
              <span>归因窗口：<strong class="mono">{{ attributionHoursOf(row) }}h</strong></span>
              <small class="mono">曝光/转化分母：{{ denominatorLabel(row) }}</small>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="已曝光用户" width="120" align="right">
          <template #default="{ row }">
            <div class="ab-exposed">
              <strong class="mono">{{ fmtUsers(row.assignmentCount) }}</strong>
              <small>仅合格进组</small>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="100" align="right">
          <template #default="{ row }">
            <button
              v-if="row.status === 'RUNNING'"
              type="button"
              class="ab-pause"
              @click="pause(row.experimentCode)"
            >
              暂停实验
            </button>
            <span v-else class="ab-paused">已暂停</span>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <el-dialog v-model="dialog" title="新建实验" width="560px">
      <el-form label-position="top" @submit.prevent="create">
        <el-form-item label="实验标识">
          <el-input v-model="form.experimentCode" placeholder="如 EXP-HOME-UI" />
        </el-form-item>
        <el-form-item label="实验名称">
          <el-input v-model="form.name" placeholder="如 首页视觉 2.0 转化测试" />
        </el-form-item>
        <div class="ab-form-grid">
          <el-form-item label="总流量 % (准入门控)">
            <el-input-number v-model="form.trafficPercent" :min="0" :max="100" controls-position="right" />
          </el-form-item>
          <el-form-item label="基准 A 权重">
            <el-input-number v-model="form.variantA" :min="1" :max="100" controls-position="right" />
          </el-form-item>
          <el-form-item label="变体 B 权重">
            <el-input-number v-model="form.variantB" :min="1" :max="100" controls-position="right" />
          </el-form-item>
          <el-form-item label="归因窗口 (小时)">
            <el-input-number v-model="form.attributionWindowHours" :min="1" :max="720" controls-position="right" />
          </el-form-item>
        </div>
        <p class="ab-dialog-note">
          曝光与转化口径：默认以命中总流量并完成分组的合格访客（<span class="mono">{{ DEFAULT_DENOMINATOR }}</span>）为分母，未进组流量回落默认页不计入分母。
        </p>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button
          type="primary"
          :disabled="!form.experimentCode || !form.name"
          @click="create"
        >
          创建并启动
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.ab-rules-banner {
  display: grid;
  gap: 6px;
  padding: 12px 24px;
  background: #f8fafc;
  border-bottom: 1px solid #e5e7eb;
  font-size: 12px;
  color: #475569;
  line-height: 1.5;
}
.ab-rules-banner strong {
  color: #0f172a;
}
.ab-error {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 14px 24px;
  color: #b91c1c;
  background: #fef2f2;
  font-size: 13px;
}
.ab-gate,
.ab-attrib,
.ab-exposed {
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: 12px;
}
.ab-gate small,
.ab-attrib small,
.ab-exposed small {
  color: #64748b;
  font-size: 11px;
}
.ab-form-grid {
  display: grid;
  grid-template-columns: repeat(2, 1fr);
  gap: 12px;
}
.ab-dialog-note {
  margin: 4px 0 0;
  padding: 10px 12px;
  border-radius: 6px;
  background: #f8fafc;
  color: #475569;
  font-size: 12px;
  line-height: 1.5;
}
</style>
