<script setup lang="ts">
import { ref, shallowRef } from 'vue'
import { Download } from '@lucide/vue'
import { type Api, describeError, downloadJson } from '../api'
import { type Kind, kindNames } from '../types'
import Modal from './Modal.vue'

const reasons = {
  MISSING_OPERATION: '候选目录缺少操作',
  DISABLED_WRITE: '候选环境停用写入',
  TENANT_UNAVAILABLE: '候选操作未授予当前租户',
  FINGERPRINT_CHANGED: '操作指纹变化',
  MISSING_FROZEN_BINDING: '活动版本缺少操作指纹',
} as const

interface ImpactPage {
  tenant: string
  checkedServices: number
  nextCursor: string | null
  items: {
    service: string
    name: string
    releaseId: string
    version: string
    activationEpoch: number
    suspended: boolean
    capabilities: { kind: Kind; key: string; operation: string; reason: keyof typeof reasons; currentBindingAvailable: boolean }[]
  }[]
}

const props = defineProps<{ api: Api }>()
const emit = defineEmits<{ close: []; open: [service: string] }>()
const file = shallowRef<File>()
const result = shallowRef<ImpactPage>()
const busy = ref(false)
const error = ref('')

function chooseFile(event: Event) {
  file.value = (event.target as HTMLInputElement).files?.[0]
  result.value = undefined
  error.value = ''
  if (file.value && file.value.size > 256 * 1024) {
    error.value = '文件不能超过 256 KiB。'
    file.value = undefined
  }
}

async function preview(append = false) {
  if (!file.value || busy.value) return
  const previous = append ? result.value : undefined
  if (!append) result.value = undefined
  busy.value = true
  error.value = ''
  try {
    const after = previous?.nextCursor
    const path = '/operations/impact' + (after ? '?after=' + encodeURIComponent(after) : '')
    const page = await props.api<ImpactPage>(path, 'POST', file.value)
    result.value = previous ? {
      ...page,
      checkedServices: previous.checkedServices + page.checkedServices,
      items: [...previous.items, ...page.items],
    } : page
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    busy.value = false
  }
}

function download() {
  if (result.value) downloadJson(`enterprise-mcp-connector-impact-${result.value.tenant}.json`, result.value)
}
</script>

<template>
  <Modal title="连接器变更影响" @close="emit('close')">
    <div class="stack" :aria-busy="busy">
      <label>连接器预检报告 JSON
        <input type="file" accept=".json,application/json" :disabled="busy" @change="chooseFile" />
      </label>
      <p class="muted">选择 check-connectors 成功生成的报告。</p>
      <button type="button" class="secondary fit" :disabled="!file || busy" @click="preview()">
        {{ busy ? '正在检查…' : '检查活动发布' }}
      </button>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <template v-if="result">
        <div class="split-heading">
          <p role="status">已检查 {{ result.checkedServices }} 个已发布服务，{{ result.items.length }} 个受影响。</p>
          <button type="button" class="secondary" :disabled="busy" @click="download"><Download :size="16" /> 下载影响报告</button>
        </div>
        <section v-for="item in result.items" :key="item.service" class="impact-service">
          <div class="split-heading">
            <div>
              <h3>{{ item.name }}</h3>
              <p><code>{{ item.service }}</code> · {{ item.version }}<span v-if="item.suspended"> · 已停用</span></p>
            </div>
            <button type="button" class="text-button" :aria-label="'打开服务 ' + item.service" @click="emit('open', item.service)">打开服务</button>
          </div>
          <div class="scroll-table">
            <table>
              <thead><tr><th>能力</th><th>操作</th><th>影响</th><th>当前绑定</th></tr></thead>
              <tbody>
                <tr v-for="capability in item.capabilities" :key="capability.kind + capability.key">
                  <td>{{ kindNames[capability.kind] }} <code class="block">{{ capability.key }}</code></td>
                  <td><code>{{ capability.operation }}</code></td>
                  <td>{{ reasons[capability.reason] }}</td>
                  <td>{{ capability.currentBindingAvailable ? '可用' : '已失效' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>
        <button v-if="result.nextCursor" type="button" class="secondary fit" :disabled="busy" @click="preview(true)">
          继续检查下一页
        </button>
      </template>
    </div>
  </Modal>
</template>

<style scoped>
.impact-service { min-width: 0; padding-top: 12px; border-top: 1px solid var(--line); }
.impact-service h3 { margin: 0; }
.impact-service p { margin: 4px 0; overflow-wrap: anywhere; }
</style>
