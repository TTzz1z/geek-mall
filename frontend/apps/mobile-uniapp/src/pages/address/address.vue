<script setup lang="ts">
import { reactive, ref } from 'vue'
import { onShow } from '@dcloudio/uni-app'
import { isLoggedIn, mobileApi } from '../../api'
import { scrollFocusedIntoView } from '../../utils/keyboard'

const addresses = ref<any[]>([])
const loading = ref(true)
const error = ref('')
const formError = ref('')
const showForm = ref(false)
const saving = ref(false)
const form = reactive({
  receiver: '',
  mobile: '',
  regionCode: '310000',
  regionName: '上海市',
  detail: '',
  isDefault: true
})

async function load() {
  loading.value = true
  error.value = ''
  if (!isLoggedIn()) {
    addresses.value = []
    loading.value = false
    return
  }
  try {
    addresses.value = await mobileApi.request('/api/v1/user/addresses')
  } catch (e) {
    error.value = e instanceof Error ? e.message : '收货地址加载失败'
  } finally {
    loading.value = false
  }
}

async function create() {
  if (saving.value) return
  formError.value = ''
  if (!form.receiver.trim() || !form.mobile.trim() || !form.detail.trim()) {
    formError.value = '请完整填写收货人、手机号和详细地址'
    return
  }
  saving.value = true
  try {
    await mobileApi.request('/api/v1/user/addresses', { method: 'POST', body: { ...form } })
    showForm.value = false
    Object.assign(form, { receiver: '', mobile: '', detail: '' })
    uni.showToast({ title: '地址已保存', icon: 'success' })
    await load()
  } catch (e) {
    formError.value = e instanceof Error ? e.message : '保存失败'
  } finally {
    saving.value = false
  }
}

async function setDefault(id: number) {
  try {
    await mobileApi.request(`/api/v1/user/addresses/${id}/default`, { method: 'POST' })
    await load()
  } catch (e) {
    uni.showToast({ title: e instanceof Error ? e.message : '设置失败', icon: 'none' })
  }
}

function goLogin() {
  uni.switchTab({ url: '/pages/user/user' })
}

onShow(load)
</script>

<template>
  <view class="page addr-page">
    <view v-if="!isLoggedIn()" class="empty state-box">
      <text>登录后管理收货地址</text>
      <view class="btn-primary cta-inline" @click="goLogin">去登录</view>
    </view>
    <view v-else-if="loading" class="empty">加载收货地址中…</view>
    <view v-else-if="error" class="empty state-box">
      <text class="warn">{{ error }}</text>
      <view class="retry-btn" @click="load">重试加载</view>
    </view>
    <template v-else>
      <view class="card">
        <view class="btn-primary" style="margin:0" @click="showForm = !showForm">
          {{ showForm ? '收起地址表单' : '新增收货地址' }}
        </view>
        <view v-if="showForm" class="form">
          <input v-model="form.receiver" class="input" placeholder="收货人姓名" @focus="scrollFocusedIntoView" />
          <input v-model="form.mobile" class="input" type="tel" placeholder="手机号" @focus="scrollFocusedIntoView" />
          <input v-model="form.regionCode" class="input" placeholder="地区编码（如 310000）" @focus="scrollFocusedIntoView" />
          <input v-model="form.regionName" class="input" placeholder="省市区名称（如 上海市）" @focus="scrollFocusedIntoView" />
          <input v-model="form.detail" class="input" placeholder="街道门牌等详细地址" @focus="scrollFocusedIntoView" />
          <text v-if="formError" class="warn" style="display:block;margin-top:10rpx">{{ formError }}</text>
          <view class="btn-primary brand" :class="{ disabled: saving }" @click="create">
            {{ saving ? '保存中…' : '保存地址' }}
          </view>
        </view>
      </view>
      <view v-if="!addresses.length" class="empty">暂无收货地址，请点击上方新增</view>
      <view v-else v-for="a in addresses" :key="a.id" class="card">
        <text class="h">{{ a.receiver }} {{ a.mobile }} <text v-if="a.isDefault" class="tag">默认</text></text>
        <text class="muted addr-detail">{{ a.regionName }} {{ a.detail }}</text>
        <view v-if="!a.isDefault" class="link" @click="setDefault(a.id)">设为默认</view>
      </view>
    </template>
  </view>
</template>

<style scoped>
.addr-page { overflow-x: hidden; }
.state-box { display: flex; flex-direction: column; align-items: center; gap: 20rpx; }
.cta-inline { min-width: 220rpx; padding: 0 36rpx; }
.retry-btn {
  padding: 14rpx 32rpx; border-radius: 999rpx; background: #17191c; color: #fff; font-size: 26rpx; font-weight: 600;
}
.h { font-weight: 700; word-break: break-word; }
.addr-detail { display: block; margin-top: 8rpx; line-height: 1.45; word-break: break-word; }
.tag { color: #ff6a2b; font-size: 22rpx; margin-left: 8rpx; }
.input { margin-top: 12rpx; min-height: 76rpx; padding: 0 20rpx; background: #f0f2f4; border-radius: 12rpx; font-size: 26rpx; }
.form { margin-top: 16rpx; }
.link { margin-top: 12rpx; color: #ff6a2b; font-weight: 600; }
</style>
