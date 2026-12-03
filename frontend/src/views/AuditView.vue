<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { RefreshCw, ScrollText } from '@lucide/vue'
import { type Api, describeError } from '../api'
import { type AuditEvent, type Page, timeLabel } from '../types'

const props = defineProps<{ api: Api }>()
const filter = ref('')
const applied = ref('')
const entries = ref<AuditEvent[]>([])
const next = ref<string | null>(null)
const loading = ref(true)
const error = ref('')
const labels: Record<string, string> = {
  SERVICE_CREATE: '创建服务', DRAFT_SAVE: '保存草稿', DRAFT_TEST: '模拟测试', RELEASE_FREEZE: '冻结候选',
  RELEASE_REVIEW: '发布审核', RELEASE_ACTIVATE: '激活版本', RELEASE_ROLLBACK: '回滚版本',
  SERVICE_SUSPEND: '停用服务', SERVICE_RESUME: '恢复服务', AGENT_CREATE: '创建 Agent',
  AGENT_ENABLE: '恢复 Agent', AGENT_SUSPEND: '停用 Agent', IDENTITY_BIND: '绑定外部身份', IDENTITY_UNBIND: '解除外部身份',
  WRITE_REQUEST: '提交业务申请', WRITE_REVIEW: '审核业务申请', WRITE_EXECUTE: '执行写入', WRITE_RECONCILE: '结果对账',
  KEY_ISSUE: '签发凭证', KEY_REVOKE: '撤销凭证', GRANT_REPLACE: '更新授权',
  MCP_CONNECT: 'MCP 连接', MCP_LIST: 'MCP 发现', MCP_CALL: '工具调用', MCP_READ: '资源读取', MCP_PROMPT: '提示词渲染',
}

async function load(append = false) {
  error.value = ''
  loading.value = true
  if (!append) applied.value = filter.value.trim()
  try {
    const params = new URLSearchParams()
    if (applied.value) params.set('service', applied.value)
    if (append && next.value) params.set('before', next.value)
    const page = await props.api<Page<AuditEvent>>('/audit?' + params)
    entries.value = [...(append ? entries.value : []), ...page.items]
    next.value = page.nextCursor
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    loading.value = false
  }
}

const tone = (result: string) => ['OK', 'APPROVED'].includes(result) ? 'ACTIVE' : result === 'STARTED' ? 'DRAFT' : 'SUSPENDED'

onMounted(() => load())
</script>

<template>
  <div class="page-heading"><div><h1>审计日志</h1><p>追溯管理变更、版本激活和 MCP 调用结果。</p></div></div>
  <section class="panel">
    <div class="panel-heading">
      <h2>审计事件</h2>
      <form class="toolbar" @submit.prevent="load()">
        <input v-model.trim="filter" aria-label="按服务标识过滤" placeholder="服务标识" maxlength="63" />
        <button class="secondary" :disabled="loading"><RefreshCw :size="16" /> 查询</button>
      </form>
    </div>
    <p v-if="error" class="error panel-message" role="alert">{{ error }}</p>
    <div v-if="entries.length" class="scroll-table">
      <table><thead><tr><th>时间 (UTC)</th><th>动作</th><th>主体 / 服务</th><th>结果</th><th>耗时</th><th>请求 ID</th></tr></thead>
        <tbody><tr v-for="entry in entries" :key="entry.id">
          <td class="muted">{{ timeLabel(entry.createdAt) }}</td>
          <td><strong>{{ labels[entry.action] ?? entry.action }}</strong><small v-if="entry.target" class="block muted audit-target" :title="entry.target">{{ entry.target }}</small></td>
          <td><span>{{ entry.subject }}</span><small class="block muted">{{ entry.service ?? '—' }}</small></td>
          <td><span class="pill" :data-state="tone(entry.result)">{{ entry.result }}</span></td>
          <td>{{ entry.durationMs }} ms</td>
          <td><code class="audit-target" :title="entry.requestId">{{ entry.requestId }}</code></td>
        </tr></tbody>
      </table>
    </div>
    <div v-else class="empty"><ScrollText :size="25" /><h3>{{ loading ? '正在加载审计…' : '没有匹配的审计事件' }}</h3></div>
    <div v-if="next" class="panel-footer"><button class="secondary" type="button" :disabled="loading" @click="load(true)">加载更早事件</button></div>
  </section>
</template>
