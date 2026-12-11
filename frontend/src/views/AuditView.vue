<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { Download, Info, RefreshCw, ScrollText } from '@lucide/vue'
import { type Api, copyText, describeError, downloadJson } from '../api'
import Modal from '../components/Modal.vue'
import { type AuditEvent, type AuditExport, type Page, timeLabel } from '../types'

const props = defineProps<{ api: Api; initialRequestId?: string }>()
const emptyFilters = {
  service: '', subject: '', action: '', result: '', target: '', requestId: '', releaseId: '', from: '', to: '',
}
const filters = reactive({ ...emptyFilters, requestId: props.initialRequestId ?? '' })
const applied = ref('')
const entries = ref<AuditEvent[]>([])
const next = ref<string | null>(null)
const exportNext = ref<string | null>(null)
const loading = ref(false)
const exporting = ref(false)
const error = ref('')
const exportStatus = ref('')
const selected = ref<AuditEvent>()
const copyStatus = ref('')
const moreFilters = ref<HTMLDetailsElement>()
const labels: Record<string, string> = {
  SERVICE_CREATE: '创建服务', DRAFT_SAVE: '保存草稿', DRAFT_TEST: '模拟测试', RELEASE_FREEZE: '冻结候选',
  RELEASE_REVALIDATE: '复验活动版本',
  RELEASE_REVIEW: '发布审核', RELEASE_ACTIVATE: '激活版本', RELEASE_ROLLBACK: '回滚版本',
  SERVICE_SUSPEND: '停用服务', SERVICE_RESUME: '恢复服务', AGENT_CREATE: '创建 Agent',
  AGENT_ENABLE: '恢复 Agent', AGENT_SUSPEND: '停用 Agent', IDENTITY_BIND: '绑定外部身份', IDENTITY_UNBIND: '解除外部身份',
  WORKLOAD_ADMIT: '登记工作负载', WORKLOAD_UNBIND: '解除工作负载登记',
  WRITE_REQUEST: '提交业务申请', WRITE_REVIEW: '审核业务申请', WRITE_WITHDRAW: '撤回业务申请',
  WRITE_EXECUTE: '执行写入', WRITE_RECONCILE: '结果对账', WRITE_RECONCILE_REQUEST: '员工请求对账',
  KEY_ISSUE: '签发凭证', KEY_REVOKE: '撤销凭证', GRANT_REPLACE: '更新授权',
  MCP_CONNECT: 'MCP 连接', MCP_LIST: 'MCP 发现', MCP_CALL: '工具调用', MCP_READ: '资源读取', MCP_PROMPT: '提示词渲染',
  MCP_CONNECTION: '业务连接调用', CONNECTION_ENABLE: '恢复业务连接', CONNECTION_SUSPEND: '停用业务连接',
  MCP_EXECUTION_ACCOUNT: '业务执行账号', EMPLOYEE_ACCOUNT_GRANT: '授予员工委托', EMPLOYEE_ACCOUNT_REVOKE: '撤销员工委托',
  EMPLOYEE_OAUTH_REVOKE: '撤销员工授权', EMPLOYEE_OAUTH_POLICY_REVOKE: '员工身份撤权',
  EMPLOYEE_OAUTH_ERP_REVOKE: 'ERP 撤权处理', EMPLOYEE_OAUTH_ERP_RECONCILE: '登记 ERP 人工核对',
  AUDIT_EXPORT: '导出审计',
}

const query = computed(() => {
  const params = new URLSearchParams()
  for (const [key, input] of Object.entries(filters)) {
    const value = input.trim()
    if (!value) continue
    if (key === 'from' || key === 'to') params.set(key, value + (value.length === 16 ? ':00Z' : 'Z'))
    else params.set(key, value)
  }
  return params.toString()
})
const busy = computed(() => loading.value || exporting.value)
const canExport = computed(() => !busy.value && entries.value.length > 0 && query.value === applied.value)

async function load(append = false) {
  if (busy.value) return
  const search = append ? applied.value : query.value
  const params = new URLSearchParams(search)
  if (append && next.value) params.set('before', next.value)
  error.value = ''
  loading.value = true
  try {
    const page = await props.api<Page<AuditEvent>>('/audit?' + params)
    if (!append) {
      applied.value = search
      exportNext.value = null
      exportStatus.value = ''
    }
    entries.value = append ? [...entries.value, ...page.items] : page.items
    next.value = page.nextCursor
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    loading.value = false
  }
}

function clear() {
  Object.assign(filters, emptyFilters)
  void load()
}

function openDetail(entry: AuditEvent) {
  selected.value = entry
  copyStatus.value = ''
}

function showRequest() {
  if (!selected.value) return
  Object.assign(filters, emptyFilters, { requestId: selected.value.requestId })
  selected.value = undefined
  if (moreFilters.value) moreFilters.value.open = true
  void load()
}

async function copyRequest() {
  if (!selected.value) return
  try {
    await copyText(selected.value.requestId)
    copyStatus.value = '已复制请求 ID。'
  } catch {
    copyStatus.value = '请选中上方请求 ID 后复制。'
  }
}

async function exportEvents(append = false) {
  if (!canExport.value) return
  const params = new URLSearchParams(applied.value)
  if (append && exportNext.value) params.set('before', exportNext.value)
  exporting.value = true
  error.value = ''
  try {
    const file = await props.api<AuditExport>('/audit/export?' + params)
    downloadJson(`enterprise-mcp-audit-${file.tenant}-${file.requestId}.json`, file)
    exportNext.value = file.nextCursor
    exportStatus.value = `已导出 ${file.items.length} 条审计事件。${file.nextCursor ? '还有更早的匹配事件。' : ''}`
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    exporting.value = false
  }
}

const tone = (result: string) => ['OK', 'APPROVED'].includes(result) ? 'ACTIVE'
  : ['STARTED', 'PENDING', 'PARTIAL'].includes(result) ? 'DRAFT' : 'SUSPENDED'

onMounted(() => load())
</script>

<template>
  <div class="page-heading"><div><h1>审计日志</h1><p>追溯管理变更、版本激活和 MCP 调用结果。</p></div></div>
  <section class="panel">
    <div class="panel-heading">
      <h2>审计事件</h2>
      <div class="toolbar">
        <button class="secondary" type="button" :disabled="!canExport" @click="exportEvents()">
          <Download :size="16" /> {{ exporting ? '正在导出…' : '导出 JSON' }}
        </button>
        <button v-if="exportNext" class="secondary" type="button" :disabled="!canExport" @click="exportEvents(true)">导出更早事件</button>
      </div>
    </div>
    <form class="audit-filters" @submit.prevent="load()">
      <fieldset class="audit-filter-grid" :disabled="busy">
        <label>服务标识<input v-model.trim="filters.service" aria-label="按服务标识过滤" maxlength="63" /></label>
        <label>主体标识<input v-model.trim="filters.subject" maxlength="63" /></label>
        <label>动作<select v-model="filters.action"><option value="">全部动作</option>
          <option v-for="(label, action) in labels" :key="action" :value="action">{{ label }}</option>
        </select></label>
        <label>结果代码<input v-model.trim="filters.result" placeholder="例如 OK" maxlength="40" /></label>
      </fieldset>
      <details ref="moreFilters" class="audit-more" :open="Boolean(initialRequestId)">
        <summary>更多筛选</summary>
        <fieldset class="audit-filter-grid" :disabled="busy">
          <label>开始时间 (UTC)<input v-model="filters.from" type="datetime-local" step="1" /></label>
          <label>结束时间 (UTC，不含)<input v-model="filters.to" type="datetime-local" step="1" /></label>
          <label>请求 ID<input v-model.trim="filters.requestId" maxlength="36" /></label>
          <label>发布 ID<input v-model.trim="filters.releaseId" maxlength="36" /></label>
          <label>目标<input v-model="filters.target" maxlength="220" /></label>
        </fieldset>
      </details>
      <div class="toolbar">
        <button class="secondary" :disabled="busy"><RefreshCw :size="16" /> 查询</button>
        <button class="secondary" type="button" :disabled="busy" @click="clear">清空筛选</button>
      </div>
    </form>
    <p v-if="error" class="error panel-message" role="alert">{{ error }}</p>
    <p v-if="exportStatus" class="success panel-message" role="status">{{ exportStatus }}</p>
    <div v-if="entries.length" class="scroll-table">
      <table><thead><tr><th>时间 (UTC)</th><th>动作</th><th>主体 / 服务</th><th>结果</th><th>耗时</th><th>请求 ID</th><th>详情</th></tr></thead>
        <tbody><tr v-for="entry in entries" :key="entry.id">
          <td class="muted">{{ timeLabel(entry.createdAt) }}</td>
          <td><strong>{{ labels[entry.action] ?? entry.action }}</strong><small v-if="entry.target" class="block muted audit-target" :title="entry.target">{{ entry.target }}</small></td>
          <td><span>{{ entry.subject }}</span><small class="block muted">{{ entry.service ?? '—' }}</small></td>
          <td><span class="pill" :data-state="tone(entry.result)">{{ entry.result }}</span></td>
          <td>{{ entry.durationMs }} ms</td>
          <td><code class="audit-target" :title="entry.requestId">{{ entry.requestId }}</code></td>
          <td><button class="icon-button" type="button" :aria-label="'查看审计事件 ' + entry.id" title="查看详情" @click="openDetail(entry)">
            <Info :size="17" />
          </button></td>
        </tr></tbody>
      </table>
    </div>
    <div v-else class="empty"><ScrollText :size="25" /><h3>{{ loading ? '正在加载审计…' : '没有匹配的审计事件' }}</h3></div>
    <div v-if="next" class="panel-footer">
      <button class="secondary" type="button" :disabled="busy || query !== applied" @click="load(true)">加载更早事件</button>
    </div>
  </section>
  <Modal v-if="selected" title="审计事件详情" @close="selected = undefined">
    <dl class="detail-list audit-detail">
      <div><dt>动作</dt><dd>{{ labels[selected.action] ?? selected.action }}</dd></div>
      <div><dt>结果</dt><dd>{{ selected.result }}</dd></div>
      <div><dt>主体标识</dt><dd>{{ selected.subject }}</dd></div>
      <div><dt>服务标识</dt><dd>{{ selected.service ?? '—' }}</dd></div>
      <div class="full-width"><dt>时间 (UTC)</dt><dd><code>{{ selected.createdAt }}</code></dd></div>
      <div class="full-width"><dt>发布 ID</dt><dd><code>{{ selected.releaseId ?? '—' }}</code></dd></div>
      <div class="full-width"><dt>目标</dt><dd><code>{{ selected.target || '—' }}</code></dd></div>
      <div class="full-width"><dt>请求 ID</dt><dd><code>{{ selected.requestId }}</code></dd></div>
    </dl>
    <div class="toolbar">
      <button class="secondary" type="button" @click="copyRequest">复制请求 ID</button>
      <button class="primary" type="button" :disabled="busy" @click="showRequest">查询同一请求</button>
    </div>
    <p v-if="copyStatus" class="muted" role="status">{{ copyStatus }}</p>
  </Modal>
</template>

<style scoped>
.audit-filters { display: grid; gap: 13px; padding: 0 18px 16px; }
.audit-filter-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 165px), 1fr)); gap: 12px; }
.audit-more summary { width: fit-content; color: var(--accent); cursor: pointer; font-size: .87rem; }
.audit-more fieldset { margin-top: 10px; }
.audit-detail { margin-bottom: 20px; }
</style>
