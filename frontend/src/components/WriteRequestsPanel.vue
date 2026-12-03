<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ClipboardCheck, RefreshCw } from '@lucide/vue'
import { type Api, describeError } from '../api'
import { type ExternalOutcome, type Page, type Service, type WriteDetail, type WriteRequest, type WriteState, timeLabel } from '../types'
import Modal from './Modal.vue'

const props = defineProps<{ api: Api; service: Service; reviewer: boolean }>()
const path = '/services/' + encodeURIComponent(props.service.slug) + '/write-requests'
const items = ref<WriteRequest[]>([])
const cursor = ref<string | null>(null)
const current = ref<WriteDetail>()
const showing = ref(false)
const note = ref('')
const evidence = ref('')
const outcome = ref<ExternalOutcome>('APPLIED')
const notice = ref('')
const error = ref('')
const dialogError = ref('')
const loading = ref(false)
const busy = ref(false)
const names: Record<WriteState, string> = {
  PENDING: '待审核', APPROVED: '已批准', REJECTED: '已驳回', EXECUTING: '执行中', SUCCEEDED: '已完成',
  UNKNOWN: '待对账', RECONCILED: '已对账', EXPIRED: '已过期',
}

function tone(state: WriteState) {
  if (state === 'SUCCEEDED' || state === 'APPROVED' || state === 'RECONCILED') return 'ACTIVE'
  if (state === 'PENDING' || state === 'UNKNOWN') return 'CANDIDATE'
  if (state === 'REJECTED' || state === 'EXPIRED') return 'REJECTED'
  return 'DRAFT'
}

async function load(append = false) {
  error.value = ''
  loading.value = true
  try {
    const after = append && cursor.value ? '?before=' + encodeURIComponent(cursor.value) : ''
    const page = await props.api<Page<WriteRequest>>(path + after)
    items.value = append ? [...items.value, ...page.items] : page.items
    cursor.value = page.nextCursor
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    loading.value = false
  }
}

async function inspect(id: string) {
  current.value = undefined
  showing.value = true
  note.value = ''
  evidence.value = ''
  dialogError.value = ''
  notice.value = ''
  busy.value = true
  try {
    current.value = await props.api<WriteDetail>(path + '/' + id)
  } catch (failure) {
    dialogError.value = describeError(failure)
  } finally {
    busy.value = false
  }
}

async function decide(approve: boolean) {
  const request = current.value?.request
  if (!request || !note.value) return
  await apply(request.id + '/decision', { approve, payloadHash: request.payloadHash, note: note.value },
    approve ? '已批准。Agent 可使用原 request_key 执行。' : '申请已驳回。')
}

async function reconcile() {
  const request = current.value?.request
  if (!request || !evidence.value) return
  await apply(request.id + '/reconciliation', { outcome: outcome.value, evidence: evidence.value }, '已记录外部执行结果。')
}

async function apply(route: string, form: object, message: string) {
  busy.value = true
  dialogError.value = ''
  try {
    await props.api(path + '/' + route, 'POST', form)
    showing.value = false
    current.value = undefined
    notice.value = message
    await load()
  } catch (failure) {
    dialogError.value = describeError(failure)
  } finally {
    busy.value = false
  }
}

function close() {
  if (!busy.value) {
    showing.value = false
    current.value = undefined
  }
}

onMounted(() => load())
</script>

<template>
  <section class="panel">
    <div class="panel-heading">
      <div><h2>业务审批</h2><p>核对 Agent 的目标与参数，审批写入或记录外部对账结果。</p></div>
      <button type="button" class="secondary" :disabled="loading" @click="load()"><RefreshCw :size="16" /> 刷新</button>
    </div>
    <p v-if="notice" class="success panel-message" role="status">{{ notice }}</p>
    <p v-if="error" class="error panel-message" role="alert">{{ error }}</p>
    <div v-if="items.length" class="scroll-table">
      <table>
        <thead><tr><th>工具 / 请求</th><th>提交主体</th><th>状态</th><th>申请时间 (UTC)</th><th>操作</th></tr></thead>
        <tbody><tr v-for="item in items" :key="item.id">
          <td><strong>{{ item.tool }}</strong><code class="block muted">{{ item.id }}</code></td>
          <td>{{ item.subject }}</td>
          <td><span class="pill" :data-state="tone(item.state)">{{ names[item.state] }}</span></td>
          <td>{{ timeLabel(item.createdAt) }}</td>
          <td><button type="button" class="text-button" @click="inspect(item.id)">打开申请</button></td>
        </tr></tbody>
      </table>
    </div>
    <div v-else class="empty"><ClipboardCheck :size="25" /><h3>{{ loading ? '正在加载…' : '暂无业务申请' }}</h3></div>
    <div v-if="cursor" class="panel-footer"><button type="button" class="secondary" :disabled="loading" @click="load(true)">加载更早申请</button></div>
  </section>
  <Modal v-if="showing" title="业务申请" @close="close">
    <div v-if="current" class="form-stack">
      <div class="snapshot-meta"><strong>{{ current.request.tool }}</strong><span class="pill" :data-state="tone(current.request.state)">{{ names[current.request.state] }}</span></div>
      <dl class="detail-list"><div><dt>提交主体</dt><dd>{{ current.request.subject }}</dd></div>
        <div><dt>失效时间 (UTC)</dt><dd>{{ timeLabel(current.request.expiresAt) }}</dd></div>
        <div class="full-width"><dt>请求标识</dt><dd><code>{{ current.request.id }}</code></dd></div>
      </dl>
      <div v-if="current.arguments" class="snapshot-json"><h3>执行参数</h3><pre>{{ JSON.stringify(current.arguments, null, 2) }}</pre></div>
      <p v-if="current.request.reviewNote" class="muted">{{ current.request.reviewer }} · {{ current.request.reviewNote }}</p>
      <p v-if="current.request.reconciliationNote" class="muted">{{ current.request.reconciledBy }} · {{ current.request.reconciliation === 'APPLIED' ? '已执行' : '未执行' }} · {{ current.request.reconciliationNote }}</p>
      <form v-if="reviewer && current.request.state === 'PENDING' && current.arguments" class="form-stack" @submit.prevent="decide(true)">
        <label>审批意见<textarea v-model.trim="note" maxlength="400" rows="3" required /></label>
        <div class="form-actions">
          <button type="button" class="secondary" :disabled="busy || !note" @click="decide(false)">驳回申请</button>
          <button class="primary" :disabled="busy || !note">批准申请</button>
        </div>
      </form>
      <form v-if="reviewer && current.request.state === 'UNKNOWN'" class="form-stack" @submit.prevent="reconcile">
        <label>外部结果<select v-model="outcome"><option value="APPLIED">已执行</option><option value="NOT_APPLIED">未执行</option></select></label>
        <label>对账证据<textarea v-model.trim="evidence" maxlength="400" rows="3" required placeholder="工单编号或外部查询记录" /></label>
        <div class="form-actions"><button class="primary" :disabled="busy || !evidence">确认对账</button></div>
      </form>
    </div>
    <p v-if="dialogError" class="error" role="alert">{{ dialogError }}</p>
    <p v-else-if="busy && !current" class="muted">正在加载申请…</p>
  </Modal>
</template>
