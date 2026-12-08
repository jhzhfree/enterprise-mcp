<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { RefreshCw, ShieldOff } from '@lucide/vue'
import { type Api, describeError } from '../api'
import Modal from '../components/Modal.vue'
import { type EmployeeRevocation, type Page, type RevocationState, timeLabel } from '../types'

const props = defineProps<{ api: Api; canReconcile: boolean }>()
const emit = defineEmits<{ audit: [requestId: string] }>()
const states: Record<RevocationState, string> = {
  PENDING: '等待 ERP 确认',
  CONFIRMED: 'ERP 已确认',
  ATTENTION: '需要人工核对',
  RECONCILED: '已登记人工核对',
}
const tones: Record<RevocationState, string> = {
  PENDING: 'CANDIDATE', CONFIRMED: 'ACTIVE', ATTENTION: 'REJECTED', RECONCILED: 'ACTIVE',
}
const results: Record<string, string> = {
  CONFIRMED: 'ERP 接口确认撤销',
  PROVIDER_MISSING: '未找到 ERP 授权配置',
  PROVIDER_CHANGED: 'ERP 授权配置已变更',
  ERP_UNAVAILABLE: 'ERP 接口未确认撤销',
  CREDENTIAL_UNAVAILABLE: '原授权凭据无法读取',
}

const filters = reactive({ connection: '', subject: '', state: '' })
const entries = ref<EmployeeRevocation[]>([])
const next = ref<string | null>(null)
const applied = ref('')
const selected = ref<EmployeeRevocation>()
const reference = ref('')
const loading = ref(false)
const saving = ref(false)
const error = ref('')
const reconciliationError = ref('')
const query = computed(() => {
  const params = new URLSearchParams()
  for (const [key, value] of Object.entries(filters)) {
    if (value) params.set(key, value)
  }
  return params.toString()
})

async function load(append = false, search = query.value) {
  if (loading.value) return
  const params = new URLSearchParams(append ? applied.value : search)
  if (append && next.value) params.set('before', next.value)
  loading.value = true
  error.value = ''
  try {
    const page = await props.api<Page<EmployeeRevocation>>('/employee-revocations?' + params)
    entries.value = append ? [...entries.value, ...page.items] : page.items
    next.value = page.nextCursor
    if (!append) applied.value = search
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    loading.value = false
  }
}

function show(entry: EmployeeRevocation) {
  selected.value = entry
  reference.value = ''
  reconciliationError.value = ''
}

async function recordReconciliation(entry: EmployeeRevocation) {
  saving.value = true
  reconciliationError.value = ''
  try {
    const updated = await props.api<EmployeeRevocation>(
      `/employee-revocations/${entry.grantId}/reconciliation`, 'POST', { reference: reference.value },
    )
    selected.value = updated
    await load(false, applied.value)
  } catch (failure) {
    reconciliationError.value = describeError(failure)
  } finally {
    saving.value = false
  }
}

onMounted(() => load())
</script>

<template>
  <div class="page-heading"><div><h1>ERP 撤权</h1><p>查询员工授权的撤销进度和人工核对记录。</p></div></div>
  <section class="panel">
    <form class="revocation-filters" @submit.prevent="load()">
      <fieldset class="revocation-grid" :disabled="loading || saving">
        <label>连接标识<input v-model.trim="filters.connection" maxlength="63" /></label>
        <label>员工主体<input v-model.trim="filters.subject" maxlength="63" /></label>
        <label>撤权状态<select v-model="filters.state">
          <option value="">全部状态</option>
          <option v-for="(label, state) in states" :key="state" :value="state">{{ label }}</option>
        </select></label>
      </fieldset>
      <div class="toolbar">
        <button class="secondary" :disabled="loading || saving"><RefreshCw :size="16" />查询</button>
      </div>
    </form>
    <p v-if="error" class="error panel-message" role="alert">{{ error }}</p>
    <div v-if="entries.length" class="scroll-table">
      <table>
        <thead><tr><th>连接</th><th>员工主体</th><th>ERP 账号</th><th>状态</th><th>处理次数</th><th>下次尝试 (UTC)</th><th>详情</th></tr></thead>
        <tbody><tr v-for="entry in entries" :key="entry.id">
          <td><code>{{ entry.connection }}</code></td>
          <td>{{ entry.subject }}</td>
          <td>{{ entry.account }}</td>
          <td><span class="pill" :data-state="tones[entry.state]">{{ states[entry.state] }}</span></td>
          <td>{{ entry.attempts }}</td>
          <td class="muted">{{ entry.nextAttemptAt ? timeLabel(entry.nextAttemptAt) : '—' }}</td>
          <td><button type="button" class="secondary" @click="show(entry)">查看详情</button></td>
        </tr></tbody>
      </table>
    </div>
    <div v-else class="empty"><ShieldOff :size="25" /><h3>{{ loading ? '正在查询…' : '没有匹配的撤权记录' }}</h3></div>
    <div v-if="next" class="panel-footer">
      <button type="button" class="secondary" :disabled="loading || saving || query !== applied" @click="load(true)">加载更早记录</button>
    </div>
  </section>

  <Modal v-if="selected" title="ERP 撤权详情" @close="!saving && (selected = undefined)">
    <div class="form-stack">
      <dl class="detail-list">
        <div><dt>员工主体</dt><dd>{{ selected.subject }}</dd></div>
        <div><dt>ERP 账号</dt><dd>{{ selected.account }}</dd></div>
        <div><dt>连接</dt><dd>{{ selected.connection }}</dd></div>
        <div><dt>撤权状态</dt><dd><span class="pill" :data-state="tones[selected.state]">{{ states[selected.state] }}</span></dd></div>
        <div><dt>发起主体</dt><dd>{{ selected.requestedBy }}</dd></div>
        <div><dt>最近处理结果</dt><dd>{{ selected.lastResult ? results[selected.lastResult] ?? selected.lastResult : '未记录' }}</dd></div>
        <div><dt>最近尝试 (UTC)</dt><dd>{{ selected.lastAttemptAt ? timeLabel(selected.lastAttemptAt) : '—' }}</dd></div>
        <div><dt>重试截止 (UTC)</dt><dd>{{ timeLabel(selected.deadlineAt) }}</dd></div>
        <div class="full-width"><dt>授权版本</dt><dd><code>{{ selected.grantId }}</code></dd></div>
        <div class="full-width"><dt>撤权请求 ID</dt><dd><code>{{ selected.requestId }}</code></dd></div>
        <template v-if="selected.reconciliation">
          <div><dt>ERP 工单号或回执号</dt><dd>{{ selected.reconciliation.reference }}</dd></div>
          <div><dt>核对登记人</dt><dd>{{ selected.reconciliation.reviewer }}</dd></div>
          <div><dt>登记时间 (UTC)</dt><dd>{{ timeLabel(selected.reconciliation.recordedAt) }}</dd></div>
        </template>
      </dl>
      <form v-if="canReconcile && selected.state === 'ATTENTION'" class="form-stack" @submit.prevent="recordReconciliation(selected)">
        <p class="muted">在 ERP 中确认原授权已撤销后，登记工单号或回执号。</p>
        <label>ERP 工单号或回执号<input v-model.trim="reference" required maxlength="120" :disabled="saving" /></label>
        <p v-if="reconciliationError" class="error" role="alert">{{ reconciliationError }}</p>
        <div class="toolbar"><button class="primary" :disabled="saving || !reference">登记人工核对</button></div>
      </form>
      <div class="toolbar">
        <button class="secondary" type="button" :disabled="saving" @click="emit('audit', selected.requestId)">查看撤权审计</button>
        <button v-if="selected.reconciliation" class="secondary" type="button" @click="emit('audit', selected.reconciliation.requestId)">查看人工核对审计</button>
      </div>
    </div>
  </Modal>
</template>

<style scoped>
.revocation-filters { display: grid; gap: 12px; padding: 16px 18px; }
.revocation-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 180px), 1fr)); gap: 12px; }
</style>
