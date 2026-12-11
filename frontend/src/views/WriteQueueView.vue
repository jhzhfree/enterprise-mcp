<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ClipboardCheck } from '@lucide/vue'
import { type Api, describeError } from '../api'
import WriteRequestDialog from '../components/WriteRequestDialog.vue'
import { type Page, type WriteRequest, timeLabel } from '../types'

const props = defineProps<{ api: Api }>()
const queues = { REVIEW: '待审核', RECONCILE: '待对账' } as const
type Queue = keyof typeof queues
type QueueItem = { service: string; request: WriteRequest }

const queue = ref<Queue>('REVIEW')
const serviceFilter = ref('')
const appliedService = ref('')
const approvalFilter = ref('')
const appliedApprovalId = ref('')
const requestedOnly = ref(false)
const appliedRequestedOnly = ref(false)
const items = ref<QueueItem[]>([])
const cursor = ref<string | null>(null)
const selected = ref<{ service: string; approvalId: string }>()
const approvalIdPattern = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i
const notice = ref('')
const error = ref('')
const loading = ref(true)

async function load(append = false) {
  const params = new URLSearchParams({ queue: queue.value })
  if (appliedService.value) params.set('service', appliedService.value)
  if (appliedApprovalId.value) params.set('approvalId', appliedApprovalId.value)
  if (queue.value === 'RECONCILE' && appliedRequestedOnly.value) params.set('requestedOnly', 'true')
  if (append && cursor.value) params.set('before', cursor.value)
  if (!append) {
    items.value = []
    cursor.value = null
  }
  error.value = ''
  loading.value = true
  try {
    const page = await props.api<Page<QueueItem>>('/write-queue?' + params)
    items.value = append ? [...items.value, ...page.items] : page.items
    cursor.value = page.nextCursor
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    loading.value = false
  }
}

function selectQueue(value: Queue) {
  queue.value = value
  if (value === 'REVIEW') {
    requestedOnly.value = false
    appliedRequestedOnly.value = false
  }
  notice.value = ''
  return load()
}

function search() {
  appliedService.value = serviceFilter.value
  appliedApprovalId.value = approvalFilter.value.toLowerCase()
  appliedRequestedOnly.value = requestedOnly.value
  notice.value = ''
  return load()
}

function inspect(item: QueueItem) {
  selected.value = { service: item.service, approvalId: item.request.id }
  notice.value = ''
}

async function openHistory() {
  const id = approvalFilter.value.toLowerCase()
  if (loading.value || !approvalIdPattern.test(id)) return
  loading.value = true
  notice.value = ''
  error.value = ''
  try {
    selected.value = await props.api<{ service: string; approvalId: string }>('/write-requests/' + id + '/reference')
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    loading.value = false
  }
}

function changed(message: string) {
  selected.value = undefined
  notice.value = message
  return load()
}

onMounted(() => load())
</script>

<template>
  <div class="page-heading"><h1>跨服务审批</h1></div>
  <nav class="tabs" aria-label="审批队列">
    <button v-for="(label, value) in queues" :key="value" type="button" :class="{ 'tab-active': queue === value }"
      :aria-pressed="queue === value" :disabled="loading" @click="selectQueue(value)">{{ label }}</button>
  </nav>
  <section class="panel" :aria-label="queues[queue]" :aria-busy="loading">
    <form class="inline-form queue-filter" @submit.prevent="search">
      <label>服务标识
        <input v-model.trim="serviceFilter" :disabled="loading" pattern="[a-z][a-z0-9\-]{2,62}" maxlength="63" placeholder="全部服务" />
      </label>
      <label>审批号
        <input v-model.trim="approvalFilter" :disabled="loading" pattern="[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}" maxlength="36" placeholder="全部审批" />
      </label>
      <label v-if="queue === 'RECONCILE'" class="check-label">
        <input v-model="requestedOnly" type="checkbox" :disabled="loading" /> 仅员工请求
      </label>
      <button class="secondary" :disabled="loading">查询</button>
      <button type="button" class="secondary" :disabled="loading || !approvalIdPattern.test(approvalFilter)" @click="openHistory">按审批号打开记录</button>
    </form>
    <p v-if="notice" class="success panel-message" role="status">{{ notice }}</p>
    <p v-if="error" class="error panel-message" role="alert">{{ error }}</p>
    <div v-if="items.length" class="scroll-table">
      <table>
        <thead><tr><th>服务标识</th><th>工具 / 请求</th><th>提交主体</th><th>申请时间 (UTC)</th><th>操作</th></tr></thead>
        <tbody><tr v-for="{ service, request } in items" :key="request.id">
          <td><code>{{ service }}</code></td>
          <td><strong>{{ request.tool }}</strong><code class="block muted">{{ request.id }}</code></td>
          <td>{{ request.subject }}</td>
          <td>
            {{ timeLabel(request.createdAt) }}
            <span v-if="request.reconciliationRequestedAt" class="block muted">员工请求对账 · {{ timeLabel(request.reconciliationRequestedAt) }}</span>
          </td>
          <td><button type="button" class="text-button" :disabled="loading" @click="inspect({ service, request })">打开申请</button></td>
        </tr></tbody>
      </table>
    </div>
    <div v-else-if="!error" class="empty"><ClipboardCheck :size="25" /><h3>{{ loading ? '正在加载…' : appliedRequestedOnly ? '暂无员工请求的待对账申请' : '暂无' + queues[queue] + '申请' }}</h3></div>
    <div v-if="cursor" class="panel-footer">
      <button type="button" class="secondary" :disabled="loading || serviceFilter !== appliedService || approvalFilter.toLowerCase() !== appliedApprovalId || requestedOnly !== appliedRequestedOnly" @click="load(true)">加载更早申请</button>
    </div>
  </section>
  <WriteRequestDialog v-if="selected" :api="api" :service="selected.service" :request-id="selected.approvalId" :reviewer="true"
    @close="selected = undefined" @changed="changed" />
</template>

<style scoped>
.queue-filter { margin: 0; padding: 14px 20px; }
</style>
