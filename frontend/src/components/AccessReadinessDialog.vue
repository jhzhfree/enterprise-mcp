<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { Download } from '@lucide/vue'
import { type Api, describeError, downloadJson } from '../api'
import { type AccessReadiness, type AccessVerdict, type ConnectionIssue, kindNames, timeLabel } from '../types'
import Modal from './Modal.vue'

const props = defineProps<{ api: Api; service: string; subject: string }>()
const emit = defineEmits<{ close: [] }>()
const path = '/services/' + encodeURIComponent(props.service) + '/grants/' + encodeURIComponent(props.subject) + '/check'
const asset = ref('')
const result = ref<AccessReadiness>()
const error = ref('')
const loading = ref(true)

const issues: Record<ConnectionIssue, string> = {
  SERVICE_UNPUBLISHED: '服务尚未激活发布。',
  SERVICE_SUSPENDED: '服务已停用。',
  AGENT_DISABLED: 'Agent 已停用。',
  CONNECTION_NOT_GRANTED: 'Agent 缺少服务连接授权。',
}
const verdicts: Record<AccessVerdict, string> = {
  ALLOWED: '通过',
  CONNECTION_BLOCKED: '连接策略未通过',
  OPERATION_UNAVAILABLE: '操作绑定失效',
  DISCOVERY_NOT_GRANTED: '缺少发现授权',
  INVOCATION_NOT_GRANTED: '缺少调用授权',
  ASSET_REQUIRED: '需指定资产',
  ASSET_NOT_GRANTED: '资产无授权',
  WRITE_SUBMISSION_NOT_GRANTED: '缺少写入申请授权',
  WRITE_APPROVAL_REQUIRED: '可提交审批',
}

function tone(verdict: AccessVerdict) {
  if (verdict === 'ALLOWED') return 'ACTIVE'
  if (verdict === 'ASSET_REQUIRED' || verdict === 'WRITE_APPROVAL_REQUIRED') return 'CANDIDATE'
  return 'REJECTED'
}

async function check() {
  loading.value = true
  result.value = undefined
  error.value = ''
  try {
    const query = asset.value ? '?asset=' + encodeURIComponent(asset.value) : ''
    result.value = await props.api<AccessReadiness>(path + query)
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    loading.value = false
  }
}

function download() {
  if (result.value) downloadJson(`enterprise-mcp-access-${props.service}-${props.subject}.json`, result.value)
}

function downloadDiscovery() {
  const report = result.value
  if (!report || report.connectionIssues.length) return
  const fields = { TOOL: 'tools', RESOURCE: 'resources', TEMPLATE: 'resourceTemplates', PROMPT: 'prompts' } as const
  const visible = { tools: [] as string[], resources: [] as string[], resourceTemplates: [] as string[], prompts: [] as string[] }
  for (const capability of report.capabilities) {
    if (capability.discovery === 'ALLOWED') visible[fields[capability.kind]].push(capability.key)
  }
  for (const keys of Object.values(visible)) keys.sort()
  downloadJson(`enterprise-mcp-discovery-${props.service}-${props.subject}.json`, { schemaVersion: 1, visible })
}

onMounted(check)
</script>

<template>
  <Modal title="授权预检" @close="emit('close')">
    <div class="form-stack">
      <p class="muted">核对 <strong>{{ subject }}</strong> 的已保存授权与活动发布。</p>
      <form class="inline-form readiness-form" @submit.prevent="check">
        <label>预检资产编号<input v-model.trim="asset" maxlength="64" pattern="[A-Za-z0-9][A-Za-z0-9_\-]{0,63}"
          placeholder="例如 SERVER-001" :disabled="loading" /></label>
        <button class="secondary" :disabled="loading">运行预检</button>
      </form>
      <p v-if="loading" class="muted" role="status">正在检查授权…</p>
      <p v-else-if="error" class="error" role="alert">{{ error }}</p>
      <template v-else-if="result">
        <ul v-if="result.connectionIssues.length" class="error connection-issues" role="status">
          <li v-for="issue in result.connectionIssues" :key="issue">{{ issues[issue] }}</li>
        </ul>
        <p v-else class="success" role="status">连接策略通过。</p>
        <dl class="detail-list">
          <div v-if="result.releaseVersion"><dt>活动版本</dt><dd>{{ result.releaseVersion }}</dd></div>
          <div v-if="result.asset"><dt>检查资产</dt><dd><code>{{ result.asset }}</code></dd></div>
          <div><dt>检查时间 (UTC)</dt><dd>{{ timeLabel(result.checkedAt) }}</dd></div>
        </dl>
        <div v-if="result.capabilities.length" class="scroll-table">
          <table>
            <thead><tr><th>活动能力</th><th>发现</th><th>调用 / 读取</th></tr></thead>
            <tbody><tr v-for="item in result.capabilities" :key="item.kind + ':' + item.key">
              <td>{{ item.title }} <small class="muted">{{ kindNames[item.kind] }}</small><code class="block muted">{{ item.key }}</code></td>
              <td><span class="pill" :data-state="tone(item.discovery)">{{ verdicts[item.discovery] }}</span></td>
              <td><span class="pill" :data-state="tone(item.invocation)">{{ verdicts[item.invocation] }}</span></td>
            </tr></tbody>
          </table>
        </div>
        <p v-else class="muted">当前没有活动能力可供检查。</p>
        <div class="form-actions">
          <button type="button" class="secondary" @click="download"><Download :size="16" /> 下载预检报告</button>
          <button v-if="!result.connectionIssues.length" type="button" class="secondary" @click="downloadDiscovery">
            <Download :size="16" /> 下载发现验收清单
          </button>
        </div>
      </template>
    </div>
  </Modal>
</template>

<style scoped>
.readiness-form { margin: 0; }
.connection-issues { padding-inline-start: 29px; margin: 0; }
</style>
