<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ClipboardCheck, KeyRound, ShieldCheck, ShieldOff } from '@lucide/vue'
import { type Api, describeError } from '../api'
import { type Access, type Capability, type Kind, type Operation, type Page, type Service, type Subject, kindNames } from '../types'
import AccessReadinessDialog from './AccessReadinessDialog.vue'

const props = defineProps<{ api: Api; service: Service; capabilities: Capability[]; operations: Operation[]; canWrite: boolean }>()
const subject = ref('')
const subjects = ref<Subject[]>([])
const next = ref<string | null>(null)
const connected = ref(false)
const policyEpoch = ref(0)
const permissions = ref<Record<string, { discover: boolean; use: boolean; assets: string; submitWrite: boolean }>>({})
const busy = ref(false)
const selected = ref(false)
const checking = ref(false)
const error = ref('')
const message = ref('')
const path = () => '/services/' + encodeURIComponent(props.service.slug) + '/grants/' + encodeURIComponent(subject.value.trim())
const idOf = (cap: Capability) => cap.kind + ':' + cap.key
const approvedWrite = (cap: Capability) => cap.kind === 'TOOL'
  && props.operations.some(op => op.key === cap.operation && op.approvalRequired)
const scoped = (kind: Kind) => kind === 'TOOL' || kind === 'TEMPLATE'

async function loadSubjects(append = false) {
  try {
    const page = await props.api<Page<Subject>>('/subjects?limit=100' + (append && next.value ? '&after=' + next.value : ''))
    subjects.value = [...(append ? subjects.value : []), ...page.items.filter(item => item.role === 'AGENT')]
    next.value = page.nextCursor
  } catch (failure) {
    error.value = describeError(failure)
  }
}

async function load() {
  selected.value = false
  if (!subject.value.trim()) return
  busy.value = true
  error.value = ''
  message.value = ''
  try {
    const access = await props.api<Access>(path())
    connected.value = access.connect
    policyEpoch.value = access.policyEpoch
    permissions.value = Object.fromEntries(props.capabilities.map(cap => {
      const scope = access.capabilities.find(item => item.kind === cap.kind && item.key === cap.key)
      return [idOf(cap), { discover: scope?.discover ?? false, use: scope?.use ?? false, assets: scope?.allowedAssets.join(', ') ?? '', submitWrite: scope?.submitWrite ?? false }]
    }))
    selected.value = true
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    busy.value = false
  }
}

async function save(revoke = false) {
  const connect = revoke ? false : connected.value
  error.value = ''
  message.value = ''
  busy.value = true
  try {
    const capabilities = connect ? props.capabilities.flatMap(cap => {
      const permission = permissions.value[idOf(cap)]
      if (!permission || (!permission.use && !permission.discover)) return []
      return [{ kind: cap.kind, key: cap.key, use: permission.use, discover: permission.discover,
        submitWrite: approvedWrite(cap) && permission.use && permission.submitWrite,
        allowedAssets: scoped(cap.kind) ? [...new Set(permission.assets.split(/[,，\s]+/).filter(Boolean))] : [] }]
    }) : []
    await props.api<Access>(path(), 'PUT', { expectedPolicyEpoch: policyEpoch.value, connect, capabilities })
    await load()
    if (!error.value) message.value = connect ? '授权已保存，下次请求生效。' : '访问授权已撤销。'
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    busy.value = false
  }
}

onMounted(() => loadSubjects())
</script>

<template>
  <section class="panel pad">
    <div class="section-heading"><span class="stat-icon green"><ShieldCheck :size="21" /></span>
      <div><h2>Agent 访问授权</h2><p>按主体、能力及资产编号授予发现或调用权限。</p></div>
    </div>
    <form class="inline-form" @submit.prevent="load">
      <label>Agent 标识<input v-model.trim="subject" list="agent-subjects" placeholder="选择或输入 Agent 标识" required :disabled="busy" @input="selected = false" /></label>
      <datalist id="agent-subjects"><option v-for="item in subjects" :key="item.slug" :value="item.slug">{{ item.name }}</option></datalist>
      <button class="secondary" :disabled="busy">加载授权</button>
      <button v-if="next" type="button" class="text-button" @click="loadSubjects(true)">加载更多主体</button>
    </form>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="message" class="success" role="status">{{ message }}</p>
    <div v-if="selected" class="access-body">
      <label class="check-label"><input v-model="connected" type="checkbox" :disabled="!canWrite || busy" /> 允许连接此服务</label>
      <div v-if="capabilities.length && connected" class="scroll-table">
        <table>
          <thead><tr><th>能力</th><th>发现</th><th>调用 / 读取</th><th>申请写入</th><th>允许访问的资产</th></tr></thead>
          <tbody>
            <tr v-for="cap in capabilities" :key="idOf(cap)">
              <td><span class="strong">{{ cap.title }}</span><code class="block muted">{{ cap.key }}</code></td>
              <td><input v-model="permissions[idOf(cap)].discover" type="checkbox" :aria-label="cap.key + ' 发现'" :disabled="!canWrite || busy" /></td>
              <td><input v-model="permissions[idOf(cap)].use" type="checkbox" :aria-label="cap.key + ' 调用'" :disabled="!canWrite || busy" /></td>
              <td><input v-if="approvedWrite(cap)" v-model="permissions[idOf(cap)].submitWrite" type="checkbox"
                :aria-label="cap.key + ' 申请写入'" :disabled="!canWrite || busy || !permissions[idOf(cap)].use" /><span v-else class="muted">—</span></td>
              <td><input v-if="scoped(cap.kind)" v-model="permissions[idOf(cap)].assets" :aria-label="cap.key + ' 资产范围'"
                placeholder="SERVER-001, SERVER-002" :disabled="!canWrite || busy" /><span v-else class="muted">{{ kindNames[cap.kind] }}</span></td>
            </tr>
          </tbody>
        </table>
      </div>
      <div class="form-actions">
        <button type="button" class="secondary" :disabled="busy" @click="checking = true"><ClipboardCheck :size="16" /> 授权预检</button>
        <template v-if="canWrite">
          <button v-if="connected" type="button" class="secondary" :disabled="busy" @click="save(true)"><ShieldOff :size="16" /> 撤销访问</button>
          <button type="button" class="primary" :disabled="busy" @click="save()"><KeyRound :size="16" /> 保存授权</button>
        </template>
      </div>
    </div>
  </section>
  <AccessReadinessDialog v-if="checking" :api="api" :service="service.slug" :subject="subject" @close="checking = false" />
</template>
