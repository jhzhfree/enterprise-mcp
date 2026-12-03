<script setup lang="ts">
import { computed, ref, shallowRef } from 'vue'
import { describeError, type Api } from '../api'
import type { Capability } from '../types'
import Modal from './Modal.vue'

interface Entry {
  method: string
  path: string
  operationId: string
  summary: string
  tool: Capability | null
  issue: string | null
}

const props = defineProps<{ api: Api; endpoint: string; usedKeys: string[]; remaining: number }>()
const emit = defineEmits<{ close: []; add: [tools: Capability[]] }>()
const file = shallowRef<File>()
const entries = shallowRef<Entry[]>()
const selected = ref<string[]>([])
const busy = ref(false)
const error = ref('')
const entryKey = (entry: Entry) => `${entry.method} ${entry.path}`
const isDuplicate = (entry: Entry) => entry.tool !== null && props.usedKeys.includes(entry.tool.key)
const chosen = computed(() => (entries.value ?? []).flatMap(entry =>
  entry.tool && selected.value.includes(entryKey(entry)) && !isDuplicate(entry) ? [entry.tool] : []))

function chooseFile(event: Event) {
  file.value = (event.target as HTMLInputElement).files?.[0]
  entries.value = undefined
  selected.value = []
  error.value = ''
  if (file.value && file.value.size > 256 * 1024) {
    error.value = '文件不能超过 256 KiB。'
    file.value = undefined
  }
}

async function preview() {
  if (!file.value || busy.value) return
  busy.value = true
  error.value = ''
  entries.value = undefined
  selected.value = []
  try {
    entries.value = await props.api<Entry[]>(props.endpoint, 'POST', file.value)
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    busy.value = false
  }
}

function add() {
  if (chosen.value.length && chosen.value.length <= props.remaining) emit('add', chosen.value)
}
</script>

<template>
  <Modal title="导入 OpenAPI" @close="emit('close')">
    <div class="stack">
      <label>OpenAPI 3.0 或 3.1 JSON 文件
        <input type="file" accept=".json,application/json" :disabled="busy" @change="chooseFile" />
      </label>
      <button type="button" class="secondary fit" :disabled="!file || busy" @click="preview">
        {{ busy ? '解析中…' : '预览操作' }}
      </button>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <template v-if="entries">
        <p v-if="entries.length === 0" class="muted" role="status">文档没有可预览的 HTTP 操作。</p>
        <ul v-else class="openapi-operations">
          <li v-for="entry in entries" :key="entryKey(entry)" class="openapi-operation">
            <label v-if="entry.tool" class="check-label">
              <input v-model="selected" type="checkbox" :value="entryKey(entry)" :disabled="isDuplicate(entry)"
                :aria-label="'选择 ' + entry.tool.key" />
              <strong>{{ entry.summary || entry.tool.title }}</strong>
            </label>
            <strong v-else>{{ entry.summary || entry.operationId || '未命名操作' }}</strong>
            <code class="openapi-route">{{ entry.method.toUpperCase() }} {{ entry.path }}</code>
            <p v-if="entry.operationId" class="muted"><code>{{ entry.operationId }}</code></p>
            <p v-if="entry.issue" class="muted">{{ entry.issue }}</p>
            <p v-else-if="isDuplicate(entry)" class="muted">当前草稿已有同名工具。</p>
            <details v-if="entry.tool" class="openapi-contracts">
              <summary>核对输入、输出和样例</summary>
              <p v-if="entry.tool.description">{{ entry.tool.description }}</p>
              <pre tabindex="0">{{ JSON.stringify({ inputSchema: entry.tool.inputSchema, outputSchema: entry.tool.outputSchema, sampleArguments: entry.tool.sampleArguments }, null, 2) }}</pre>
            </details>
          </li>
        </ul>
        <p v-if="chosen.length > remaining" class="error" role="alert">当前草稿还可加入 {{ remaining }} 项能力。</p>
        <button type="button" class="primary fit" :disabled="!chosen.length || chosen.length > remaining" @click="add">
          加入草稿<span v-if="chosen.length">（{{ chosen.length }}）</span>
        </button>
      </template>
    </div>
  </Modal>
</template>

<style scoped>
.openapi-operations { display: grid; gap: 10px; list-style: none; margin: 0; padding: 0; }
.openapi-operation { display: grid; gap: 5px; min-width: 0; border: 1px solid var(--line); border-radius: 9px; padding: 10px; }
.openapi-operation p { margin: 0; overflow-wrap: anywhere; }
.openapi-route { width: fit-content; background: #eef5ef; border-radius: 5px; padding: 3px 6px; }
.openapi-contracts { font-size: .86rem; }
.openapi-contracts summary { cursor: pointer; }
.openapi-contracts pre { overflow: auto; max-height: 230px; background: #eef5ef; border-radius: 8px; padding: 10px; }
</style>
