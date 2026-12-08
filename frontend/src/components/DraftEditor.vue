<script setup lang="ts">
import { computed, ref } from 'vue'
import { Beaker, ChevronDown, FileUp, ListPlus, Plus, Save, Trash2 } from '@lucide/vue'
import { type Api, describeError } from '../api'
import { blankCapability, inventoryExample, maintenanceExample } from '../example'
import { kindNames, type Capability, type Draft, type Kind, type Operation, type Service, type TestReport } from '../types'
import OpenApiImportDialog from './OpenApiImportDialog.vue'

const props = defineProps<{
  api: Api; service: Service; operations: Operation[]; report: TestReport | null; canWrite: boolean
}>()
const emit = defineEmits<{ saved: [value: Service]; tested: [value: TestReport] }>()
const path = '/services/' + encodeURIComponent(props.service.slug)
const name = ref(props.service.draft.name)
const description = ref(props.service.draft.description)
const instructions = ref(props.service.draft.instructions)
let nextId = 0
const stringify = (value: unknown) => JSON.stringify(value ?? {}, null, 2)

function editor(cap: Capability) {
  return {
    id: nextId++, initiallyOpen: !cap.title, cap: JSON.parse(JSON.stringify(cap)) as Capability,
    input: stringify(cap.inputSchema), output: stringify(cap.outputSchema), sample: stringify(cap.sampleArguments),
  }
}

const rows = ref(props.service.draft.capabilities.map(editor))
const kinds = Object.entries(kindNames) as [Kind, string][]
const selectedKind = ref<Kind>('TOOL')
const canInsertExample = computed(() => rows.value.length === 0 && props.operations.some(op => op.key === 'inventory_disk_read'))
const canInsertMaintenance = computed(() => !rows.value.some(row => row.cap.key === 'request_maintenance')
  && props.operations.some(op => op.key === 'maintenance_request_create'))
const initial = fingerprint()
const dirty = computed(() => fingerprint() !== initial)
const busy = ref('')
const error = ref('')
const importing = ref(false)
const toolKeys = computed(() => rows.value.filter(row => row.cap.kind === 'TOOL').map(row => row.cap.key))

function fingerprint() {
  return JSON.stringify({ name: name.value, description: description.value, instructions: instructions.value, rows: rows.value })
}

function add() {
  rows.value.push(editor(blankCapability(selectedKind.value, props.operations.find(op => !op.approvalRequired)?.key)))
}

function addImported(tools: Capability[]) {
  rows.value.push(...tools.map(tool => ({ ...editor(tool), initiallyOpen: true })))
  importing.value = false
}

function payload(): Draft {
  const capabilities = rows.value.map(row => {
    const cap = { ...row.cap }
    try {
      if (cap.kind === 'TOOL') {
        cap.inputSchema = JSON.parse(row.input)
        cap.sampleArguments = JSON.parse(row.sample)
      }
      if (cap.kind === 'TOOL' || cap.kind === 'TEMPLATE') cap.outputSchema = JSON.parse(row.output)
    } catch {
      throw new SyntaxError(`${cap.title || cap.key || '能力'} 的 Schema 或样例参数不是有效 JSON。`)
    }
    return cap
  })
  return { name: name.value, description: description.value, instructions: instructions.value, capabilities }
}

async function save() {
  busy.value = 'save'
  error.value = ''
  try {
    const saved = await props.api<Service>(path + '/draft', 'PUT', { expectedDraftVersion: props.service.draftVersion, draft: payload() })
    emit('saved', saved)
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    busy.value = ''
  }
}

async function test() {
  busy.value = 'test'
  error.value = ''
  try {
    emit('tested', await props.api<TestReport>(path + '/tests', 'POST', { expectedDraftVersion: props.service.draftVersion }))
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    busy.value = ''
  }
}
</script>

<template>
  <form class="stack" novalidate @submit.prevent="save">
    <section class="panel pad">
      <div class="split-heading"><div><h2>服务草稿</h2><p>草稿修订 {{ service.draftVersion }} · 保存后可以运行模拟校验。</p></div>
        <div v-if="canWrite" class="toolbar">
          <button type="button" class="secondary" :disabled="!!busy || dirty || !rows.length" @click="test"><Beaker :size="17" /> {{ busy === 'test' ? '验证中…' : '运行模拟测试' }}</button>
          <button class="primary" :disabled="!!busy || !dirty"><Save :size="16" /> {{ busy === 'save' ? '保存中…' : '保存草稿' }}</button>
        </div>
      </div>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <fieldset :disabled="!canWrite || !!busy" class="form-grid">
        <label>服务名称<input v-model.trim="name" required maxlength="120" /></label>
        <label>描述<input v-model="description" maxlength="400" /></label>
        <label class="full-width">服务指令<textarea v-model="instructions" maxlength="2400" rows="2" placeholder="说明服务用途和调用约定" /></label>
      </fieldset>
    </section>
    <section v-if="report" class="panel pad">
      <div class="split-heading"><div><h2>模拟测试报告</h2><p>{{ report.cases.length }} 项能力 · 模拟数据</p></div>
        <span class="pill" :data-state="report.passed ? 'ACTIVE' : 'REJECTED'" role="status">{{ report.passed ? '测试通过' : '测试失败' }}</span>
      </div>
      <ul class="compact-list">
        <li v-for="item in report.cases" :key="item.kind + ':' + item.key"><code>{{ item.key }}</code><span>{{ item.passed ? '通过' : item.code }}</span></li>
      </ul>
    </section>
    <section class="panel pad">
      <div class="split-heading">
        <div><h2>能力配置</h2><p>{{ rows.length }} / 100 项</p></div>
        <div v-if="canWrite" class="toolbar">
          <button type="button" class="secondary" :disabled="!!busy || rows.length >= 100" @click="importing = true">
            <FileUp :size="16" /> 导入 OpenAPI
          </button>
          <button v-if="canInsertExample" type="button" class="secondary" :disabled="!!busy"
            @click="rows = inventoryExample().map(editor)"><ListPlus :size="17" /> 插入巡检示例</button>
          <button v-if="canInsertMaintenance" type="button" class="secondary" :disabled="!!busy || rows.length >= 100"
            @click="rows.push(editor(maintenanceExample()))"><ListPlus :size="17" /> 加入维护工单示例</button>
          <select v-model="selectedKind" aria-label="能力类型"><option v-for="[id, label] in kinds" :key="id" :value="id">{{ label }}</option></select>
          <button type="button" class="secondary" :disabled="!!busy || rows.length >= 100" @click="add"><Plus :size="16" /> 添加能力</button>
        </div>
      </div>
      <div v-if="!rows.length" class="inline-empty">添加工具、资源或提示词，配置后保存到当前草稿。</div>
      <details v-for="(row, index) in rows" :key="row.id" class="capability-editor" :open="row.initiallyOpen">
        <summary><span class="pill" data-state="DRAFT">{{ kindNames[row.cap.kind] }}</span><strong>{{ row.cap.title || '新能力' }}</strong>
          <code>{{ row.cap.key }}</code><ChevronDown :size="16" /></summary>
        <fieldset :disabled="!canWrite || !!busy" class="form-grid capability-fields">
          <label>标题<input v-model.trim="row.cap.title" required maxlength="120" /></label>
          <label>{{ row.cap.kind === 'RESOURCE' || row.cap.kind === 'TEMPLATE' ? '资源 URI' : '能力名称' }}<input v-model.trim="row.cap.key" required maxlength="210" /></label>
          <label class="full-width">描述<textarea v-model="row.cap.description" maxlength="600" rows="2" /></label>
          <label v-if="row.cap.kind === 'TOOL' || row.cap.kind === 'TEMPLATE'" class="full-width">后端操作
            <select v-model="row.cap.operation" required>
              <option disabled value="">选择预登记操作</option>
              <option v-for="operation in operations.filter(op => row.cap.kind === 'TOOL' || !op.approvalRequired)" :key="operation.key"
                :value="operation.key">{{ operation.title }} · {{ operation.approvalRequired ? '需审批' : '只读' }}{{ operation.connection ? ` · ${operation.connection.environment === 'PRODUCTION' ? '生产' : '测试'} · ${operation.connection.key}` : '' }}</option>
            </select>
          </label>
          <template v-if="row.cap.kind === 'TOOL'">
            <label>输入 Schema<textarea v-model="row.input" class="code-input" rows="8" spellcheck="false" required /></label>
            <label>样例参数<textarea v-model="row.sample" class="code-input" rows="8" spellcheck="false" required /></label>
          </template>
          <label v-if="row.cap.kind === 'TOOL' || row.cap.kind === 'TEMPLATE'" class="full-width">输出 Schema
            <textarea v-model="row.output" class="code-input" rows="9" spellcheck="false" required />
          </label>
          <label v-if="row.cap.kind === 'TEMPLATE'">样例资产<input v-model.trim="row.cap.sampleAsset" maxlength="64" required /></label>
          <label v-if="row.cap.kind === 'RESOURCE'" class="full-width">资源内容<textarea v-model="row.cap.text" maxlength="8192" rows="5" required /></label>
          <template v-if="row.cap.kind === 'PROMPT'">
            <label class="full-width">提示词模板<textarea v-model="row.cap.message" maxlength="4096" rows="5" required /></label>
            <div class="full-width stack">
              <div v-for="(arg, argIndex) in row.cap.arguments" :key="argIndex" class="inline-form">
                <label>参数名<input v-model.trim="arg.name" maxlength="64" required /></label>
                <label>说明<input v-model="arg.description" maxlength="240" /></label>
                <label class="check-label"><input v-model="arg.required" type="checkbox" /> 必填</label>
                <button type="button" class="icon-button" aria-label="移除提示词参数" @click="row.cap.arguments?.splice(argIndex, 1)"><Trash2 :size="16" /></button>
              </div>
              <button v-if="canWrite" type="button" class="secondary fit" :disabled="(row.cap.arguments?.length ?? 0) >= 12"
                @click="row.cap.arguments?.push({ name: '', description: '', required: true })"><Plus :size="16" /> 添加参数</button>
            </div>
          </template>
          <button v-if="canWrite" type="button" class="danger-text fit" @click="rows.splice(index, 1)"><Trash2 :size="16" /> 移除此能力</button>
        </fieldset>
      </details>
    </section>
  </form>
  <OpenApiImportDialog v-if="importing" :api="api" :endpoint="path + '/openapi-preview'" :used-keys="toolKeys"
    :remaining="100 - rows.length" @close="importing = false" @add="addImported" />
</template>
