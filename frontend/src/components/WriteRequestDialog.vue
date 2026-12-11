<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { type Api, ApiError, describeError } from '../api'
import { type ExternalOutcome, type WriteDetail, timeLabel, writeStateNames, writeStateTone } from '../types'
import Modal from './Modal.vue'

const props = defineProps<{ api: Api; service: string; requestId: string; reviewer: boolean }>()
const emit = defineEmits<{ close: []; changed: [message: string] }>()
const path = '/services/' + encodeURIComponent(props.service) + '/write-requests/' + encodeURIComponent(props.requestId)
const current = ref<WriteDetail>()
const note = ref('')
const evidence = ref('')
const outcome = ref<ExternalOutcome | ''>('')
const error = ref('')
const busy = ref(true)

onMounted(async () => {
  try {
    current.value = await props.api<WriteDetail>(path)
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    busy.value = false
  }
})

async function decide(approve: boolean) {
  const request = current.value?.request
  if (!request || !note.value) return
  await apply('/decision', { approve, payloadHash: request.payloadHash, note: note.value },
    approve ? '已批准。Agent 可使用原 request_key 执行。' : '申请已驳回。')
}

async function reconcile() {
  if (busy.value || !outcome.value || !evidence.value) return
  await apply('/reconciliation', { outcome: outcome.value, evidence: evidence.value }, '已记录外部执行结果。')
}

async function apply(route: string, form: object, message: string) {
  busy.value = true
  error.value = ''
  try {
    await props.api(path + route, 'POST', form)
    emit('changed', message)
  } catch (failure) {
    error.value = describeError(failure)
    if (failure instanceof ApiError && (failure.status === 403 || failure.status === 404 || failure.status === 409)) {
      current.value = undefined
      outcome.value = ''
      if (failure.status === 409) {
        try {
          current.value = await props.api<WriteDetail>(path)
        } catch (refreshFailure) {
          error.value = describeError(refreshFailure)
        }
      }
    }
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <Modal title="业务申请" @close="!busy && emit('close')">
    <div v-if="current" class="form-stack">
      <div class="snapshot-meta">
        <strong>{{ current.request.tool }}</strong>
        <span class="pill" :data-state="writeStateTone(current.request.state)">{{ writeStateNames[current.request.state] }}</span>
      </div>
      <dl class="detail-list"><div><dt>服务标识</dt><dd><code>{{ service }}</code></dd></div>
        <div v-if="current.request.connectionKey"><dt>业务连接</dt><dd><code>{{ current.request.connectionKey }}</code></dd></div>
        <div v-if="current.request.executionAccount"><dt>业务执行账号</dt><dd><code>{{ current.request.executionAccount }}</code></dd></div>
        <div><dt>提交主体</dt><dd>{{ current.request.subject }}</dd></div>
        <div><dt>失效时间 (UTC)</dt><dd>{{ timeLabel(current.request.expiresAt) }}</dd></div>
        <div v-if="current.request.reconciliationRequestedAt"><dt>员工请求对账 (UTC)</dt><dd>{{ timeLabel(current.request.reconciliationRequestedAt) }}</dd></div>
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
        <label>外部结果<select v-model="outcome" required :disabled="busy"><option disabled value="">请选择核实后的结论</option><option value="APPLIED">已执行</option><option value="NOT_APPLIED">未执行</option></select></label>
        <label>对账证据<textarea v-model.trim="evidence" maxlength="400" rows="3" required placeholder="工单编号或外部查询记录" /></label>
        <div class="form-actions"><button class="primary" :disabled="busy || !outcome || !evidence">确认对账</button></div>
      </form>
    </div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-else-if="busy && !current" class="muted">正在加载申请…</p>
  </Modal>
</template>
