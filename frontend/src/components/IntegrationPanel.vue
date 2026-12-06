<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { Copy, Plug } from '@lucide/vue'
import { copyText } from '../api'

const props = defineProps<{ slug: string; endpointBase: string; modern: boolean; active: boolean }>()
const instructions = {
  http: '在客户端选择 Streamable HTTP，使用管理员分配的 Agent 凭证。配置字段名称以客户端版本为准。',
  embedded: '安装源码中的 integrations/node 包，在应用服务端从凭证管理器注入 EMP_AGENT_KEY。',
  cli: '在源码目录运行命令，先为进程设置 EMP_AGENT_KEY。检查只连接和列出工具，可在 CI 中使用。',
  stdio: '将脚本路径改为本机绝对路径，由宿主进程向子进程注入 EMP_AGENT_KEY。',
}
type Protocol = 'legacy' | 'modern'
const kind = ref<keyof typeof instructions>('http')
const protocol = ref<Protocol>('legacy')
const mode = computed(() => kind.value === 'stdio' ? 'legacy' : protocol.value)
const endpoint = computed(() => props.endpointBase + '/' + mode.value)
const version = computed(() => mode.value === 'legacy' ? '2025-11-25' : '2026-07-28')
const status = ref('')
const example = computed(() => {
  switch (kind.value) {
    case 'embedded':
      return [
        "import { EnterpriseMcpClient } from '@enterprise-mcp-publisher/client'",
        '',
        'const token = process.env.EMP_AGENT_KEY',
        "if (!token) throw new Error('Set EMP_AGENT_KEY')",
        'const client = new EnterpriseMcpClient({',
        '  endpoint: ' + JSON.stringify(endpoint.value) + ',',
        '  token,',
        '})',
        'const { tools, nextCursor } = await client.listTools()',
      ].join('\n')
    case 'cli':
      return 'EMP_MCP_ENDPOINT=' + JSON.stringify(endpoint.value) + ' node integrations/node/cli.mjs check'
    case 'stdio':
      return JSON.stringify({ mcpServers: { [props.slug]: {
        command: 'node',
        args: ['/path/to/enterprise-mcp/integrations/node/stdio.mjs'],
        env: { EMP_MCP_ENDPOINT: endpoint.value },
      } } }, null, 2)
    default:
      return JSON.stringify({ url: endpoint.value, transport: 'streamable-http', protocolVersion: version.value,
        headers: { Authorization: 'Bearer <Agent token>' } }, null, 2)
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
    <div class="section-heading">
      <div class="stat-icon green"><Plug :size="21" /></div>
      <h2 id="integration-title">软件接入</h2>
    </div>
    <p v-if="!active" class="inline-empty">服务发布并启用后，已授权的 Agent 可以连接。</p>
    <div class="integration-settings">
      <label><span id="integration-kind-label">接入方式</span>
        <select v-model="kind" aria-labelledby="integration-kind-label">
          <option value="http">原生 MCP 客户端</option>
          <option value="embedded">内嵌 Node.js / TypeScript</option>
          <option value="cli">独立进程 / CI</option>
          <option value="stdio">仅支持 stdio 的客户端</option>
        </select>
      </label>
      <label><span id="integration-protocol-label">协议版本</span>
        <select :value="mode" :disabled="kind === 'stdio' || !modern" aria-labelledby="integration-protocol-label"
          @change="protocol = ($event.target as HTMLSelectElement).value as Protocol">
          <option value="legacy">Legacy 2025-11-25</option>
          <option v-if="modern" value="modern">Modern 2026-07-28</option>
        </select>
      </label>
    </div>
    <label>MCP 端点<input class="mono" readonly :value="endpoint" /></label>
    <p class="muted">{{ instructions[kind] }}</p>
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
