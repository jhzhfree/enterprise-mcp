<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { Copy, Download, Plug } from '@lucide/vue'
import { copyText, downloadJson } from '../api'
import type { ConnectionProfile, McpProtocol } from '../types'

const props = defineProps<{ profile: ConnectionProfile & { origin: string }; active: boolean }>()
const emit = defineEmits<{ checkAccess: [] }>()
const instructions = {
  http: '在客户端选择 Streamable HTTP，使用管理员分配的 Agent 凭证。配置字段名称以客户端版本为准。',
  embedded: '安装源码中的 integrations/node 包，在应用服务端提供 Agent 凭证。',
  python: '安装 integrations/python/client 生成的 wheel，在应用进程中提供 Agent 凭证。',
  cli: '将下载的 JSON 放在当前目录，并为进程设置 EMP_AGENT_KEY。预检只连接和发现工具。',
  pythonCli: '在已安装 Python 客户端的环境中运行。将下载的 JSON 放在当前目录，并为进程设置 EMP_AGENT_KEY。',
  stdio: '将脚本路径改为本机绝对路径，由宿主进程向子进程注入 EMP_AGENT_KEY。',
}
const kind = ref<keyof typeof instructions>('http')
const protocol = ref<McpProtocol>('legacy')
const selectedEndpoint = computed(() => {
  const mode = kind.value === 'stdio' ? 'legacy' : protocol.value
  return props.profile.endpoints.find(endpoint => endpoint.protocol === mode) ?? props.profile.endpoints[0]
})
const endpoint = computed(() => props.profile.origin + selectedEndpoint.value.path)
const filename = computed(() => `enterprise-mcp-${props.profile.tenant}-${props.profile.service}-connection.json`)
const oauthBearer = computed(() => props.profile.authentication.oauthIssuers.some(issuer => !issuer.requireDpop))
const oauthDpop = computed(() => props.profile.authentication.oauthIssuers.length > 0)
const bearer = computed(() => props.profile.authentication.apiKeyEnabled || oauthBearer.value)
const methods = computed(() => [
  props.profile.authentication.apiKeyEnabled ? 'API Key' : '',
  oauthBearer.value ? 'OAuth Bearer' : '',
  oauthDpop.value ? 'OAuth DPoP' : '',
].filter(Boolean))
const status = ref('')
const example = computed(() => {
  switch (kind.value) {
    case 'embedded':
      return [
        "import { EnterpriseMcpClient } from '@enterprise-mcp-publisher/client'",
        '',
        ...(bearer.value
          ? ['const token = process.env.EMP_AGENT_KEY', "if (!token) throw new Error('Set EMP_AGENT_KEY')"]
          : ["import { authorize } from './authorize.mjs'"]),
        'const client = new EnterpriseMcpClient({',
        '  endpoint: ' + JSON.stringify(endpoint.value) + ',',
        bearer.value ? '  token,' : '  authorize,',
        '})',
        'const { tools, nextCursor } = await client.listTools()',
      ].join('\n')
    case 'python':
      return [
        bearer.value ? 'import os' : 'from authorize import authorize',
        'from enterprise_mcp_client import EnterpriseMcpClient',
        '',
        'client = EnterpriseMcpClient(',
        '    ' + JSON.stringify(endpoint.value) + ',',
        bearer.value ? '    token=os.environ["EMP_AGENT_KEY"],' : '    authorize=authorize,',
        ')',
        'page = client.list_tools()',
      ].join('\n')
    case 'cli':
      return 'node integrations/node/cli.mjs check --profile ' + filename.value + ' --protocol ' + selectedEndpoint.value.protocol
    case 'pythonCli':
      return 'python -m enterprise_mcp_client check --profile ' + filename.value + ' --protocol ' + selectedEndpoint.value.protocol
    case 'stdio':
      return JSON.stringify({ mcpServers: { [props.profile.service]: {
        command: 'node',
        args: ['/path/to/enterprise-mcp/integrations/node/stdio.mjs'],
        env: { EMP_MCP_ENDPOINT: endpoint.value },
      } } }, null, 2)
    default:
      return JSON.stringify({ url: endpoint.value, transport: props.profile.transport,
        protocolVersion: selectedEndpoint.value.protocolVersion,
        headers: bearer.value ? { Authorization: 'Bearer <Agent token>' }
          : { Authorization: 'DPoP <OAuth access token>', DPoP: '<Per-request proof>' } }, null, 2)
  }
})

async function copyExample() {
  try {
    await copyText(example.value)
    status.value = '已复制接入示例。'
  } catch {
    status.value = '无法访问剪贴板，请手动复制。'
  }
}

watch(example, () => { status.value = '' })
</script>

<template>
  <section class="panel pad stack" aria-labelledby="integration-title">
    <div class="split-heading">
      <div class="section-heading">
        <div class="stat-icon green"><Plug :size="21" /></div>
        <h2 id="integration-title">软件接入</h2>
      </div>
      <button type="button" class="secondary" @click="downloadJson(filename, profile)"><Download :size="16" /> 下载接入配置</button>
    </div>
    <p v-if="!active" class="inline-empty">服务发布并启用后，已授权的 Agent 可以连接。</p>
    <div class="integration-settings">
      <label><span id="integration-kind-label">接入方式</span>
        <select v-model="kind" aria-labelledby="integration-kind-label">
          <option value="http">原生 MCP 客户端</option>
          <option value="embedded">内嵌 Node.js / TypeScript</option>
          <option value="python">内嵌 Python</option>
          <option v-if="bearer" value="cli">独立进程 / CI（Node.js）</option>
          <option v-if="bearer" value="pythonCli">独立进程 / CI（Python）</option>
          <option v-if="bearer" value="stdio">仅支持 stdio 的客户端</option>
        </select>
      </label>
      <label><span id="integration-protocol-label">协议版本</span>
        <select :value="selectedEndpoint.protocol" :disabled="kind === 'stdio' || profile.endpoints.length === 1"
          aria-labelledby="integration-protocol-label" @change="protocol = ($event.target as HTMLSelectElement).value as McpProtocol">
          <option v-for="entry in profile.endpoints" :key="entry.protocol" :value="entry.protocol">
            {{ entry.protocol === 'legacy' ? 'Legacy' : 'Modern' }} {{ entry.protocolVersion }}
          </option>
        </select>
      </label>
    </div>
    <label>MCP 端点<input class="mono" readonly :value="endpoint" /></label>
    <p v-if="methods.length" class="muted">部署启用的认证方式为 {{ methods.join('、') }}。</p>
    <p v-else class="inline-empty">部署管理员启用 Agent 认证后可连接。</p>
    <div class="toolbar">
      <p class="muted">{{ instructions[kind] }}</p>
      <button type="button" class="text-button" @click="emit('checkAccess')">核对 Agent 权限</button>
    </div>
    <div class="snapshot-json">
      <div class="split-heading">
        <h3>接入示例</h3>
        <button type="button" class="secondary" @click="copyExample"><Copy :size="16" /> 复制示例</button>
      </div>
      <pre>{{ example }}</pre>
      <p v-if="status" class="muted" role="status">{{ status }}</p>
    </div>
  </section>
</template>

<style scoped>
.integration-settings { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 230px), 1fr)); gap: 14px; }
</style>
