<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { Copy, KeyRound, Plus, UserRound, UsersRound } from '@lucide/vue'
import { type Api, copyText, describeError } from '../api'
import { type IssuedKey, type KeyInfo, type Page, type Subject, roleNames, timeLabel } from '../types'
import Modal from '../components/Modal.vue'

const props = defineProps<{ api: Api; canWrite: boolean }>()
type BindingIssuer = { issuer: string; allowManagedWorkloads: boolean }
type WorkloadRegistration = { id: string; issuer: string | null; clientId: string | null }
const subjects = ref<Subject[]>([])
const next = ref<string | null>(null)
const error = ref('')
const modalError = ref('')
const loading = ref(true)
const busy = ref(false)
const mode = ref<'subject' | 'keys' | 'identity' | null>(null)
const form = ref({ slug: '', name: '' })
const activeSubject = ref<Subject>()
const keys = ref<KeyInfo[]>([])
const nextKey = ref<string | null>(null)
const issued = ref<IssuedKey>()
const pendingRevoke = ref<KeyInfo>()
const days = ref(30)
const copied = ref(false)
const issuers = ref<BindingIssuer[]>([])
const issuer = ref('')
const externalSubject = ref('')
const managedWorkload = ref(false)
const allowsManagedWorkloads = computed(() => issuers.value.some(
  profile => profile.issuer === issuer.value && profile.allowManagedWorkloads,
))
const statusReason = ref('')
const identityNotice = ref('')
const workloadRegistrations = ref<WorkloadRegistration[]>([])
const nextRegistration = ref<string | null>(null)
const pendingUnbind = ref<WorkloadRegistration>()

async function load(append = false) {
  error.value = ''
  loading.value = true
  try {
    const data = await props.api<Page<Subject>>('/subjects' + (append && next.value ? '?after=' + next.value : ''))
    subjects.value = [...(append ? subjects.value : []), ...data.items]
    next.value = data.nextCursor
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    loading.value = false
  }
}

function createForm() {
  form.value = { slug: '', name: '' }
  modalError.value = ''
  mode.value = 'subject'
}

async function create() {
  busy.value = true
  modalError.value = ''
  try {
    await props.api('/subjects', 'POST', form.value)
    mode.value = null
    await load()
  } catch (failure) {
    modalError.value = describeError(failure)
  } finally {
    busy.value = false
  }
}

const credentialPath = () => '/subjects/' + encodeURIComponent(activeSubject.value!.slug) + '/api-keys'
const registrationPath = () => '/subjects/' + encodeURIComponent(activeSubject.value!.slug) + '/managed-workloads'

async function loadKeys(append = false) {
  const data = await props.api<Page<KeyInfo>>(credentialPath() + (append && nextKey.value ? '?after=' + nextKey.value : ''))
  keys.value = [...(append ? keys.value : []), ...data.items]
  nextKey.value = data.nextCursor
}

async function loadRegistrations(append = false) {
  const after = append && nextRegistration.value ? '?after=' + nextRegistration.value : ''
  const data = await props.api<Page<WorkloadRegistration>>(registrationPath() + after)
  workloadRegistrations.value = [...(append ? workloadRegistrations.value : []), ...data.items]
  nextRegistration.value = data.nextCursor
}

async function openIdentity(subject: Subject) {
  activeSubject.value = subject
  mode.value = 'identity'
  issuers.value = []
  issuer.value = ''
  externalSubject.value = ''
  managedWorkload.value = false
  statusReason.value = ''
  identityNotice.value = ''
  workloadRegistrations.value = []
  nextRegistration.value = null
  pendingUnbind.value = undefined
  await keyAction(async () => {
    const [profiles] = await Promise.all([
      props.api<BindingIssuer[]>('/oauth/issuer-profiles'),
      loadRegistrations(),
    ])
    issuers.value = profiles
    issuer.value = issuers.value[0]?.issuer ?? ''
  })
}

async function changeIdentity(bind: boolean) {
  if (!activeSubject.value || !issuer.value || !externalSubject.value) return
  const slug = encodeURIComponent(activeSubject.value.slug)
  const managed = bind && allowsManagedWorkloads.value && managedWorkload.value
  await keyAction(async () => {
    await props.api('/subjects/' + slug + '/external-identity', 'PUT',
      { issuer: issuer.value, externalSubject: externalSubject.value, bind, ...(managed && { managedWorkload: true }) })
    identityNotice.value = managed ? '已登记 Octop 工作负载。请在服务的访问授权中设置所需能力和资源范围。'
      : bind ? '已绑定外部身份。' : '外部身份已解除绑定。'
    externalSubject.value = ''
    pendingUnbind.value = undefined
    if (managed || !bind) await loadRegistrations()
  })
}

async function unbindWorkload() {
  const registration = pendingUnbind.value
  if (!registration) return
  await keyAction(async () => {
    await props.api(registrationPath() + '/' + registration.id, 'DELETE')
    pendingUnbind.value = undefined
    identityNotice.value = '已解除 Octop 工作负载绑定。'
    await loadRegistrations()
  })
}

async function toggleSubject() {
  if (!activeSubject.value || !statusReason.value) return
  const slug = encodeURIComponent(activeSubject.value.slug)
  const enabled = !activeSubject.value.enabled
  await keyAction(async () => {
    activeSubject.value = await props.api<Subject>('/subjects/' + slug + '/status', 'PUT',
      { enabled, reason: statusReason.value })
    identityNotice.value = enabled ? 'Agent 已恢复。' : 'Agent 已停用。新的认证请求将被拒绝。'
    statusReason.value = ''
    await load()
  })
}

async function openKeys(subject: Subject) {
  activeSubject.value = subject
  mode.value = 'keys'
  issued.value = undefined
  pendingRevoke.value = undefined
  copied.value = false
  keys.value = []
  nextKey.value = null
  modalError.value = ''
  await keyAction(() => loadKeys())
}

async function keyAction(action: () => Promise<void>) {
  busy.value = true
  modalError.value = ''
  try {
    await action()
  } catch (failure) {
    modalError.value = describeError(failure)
  } finally {
    busy.value = false
  }
}

async function issue() {
  await keyAction(async () => {
    issued.value = await props.api<IssuedKey>(credentialPath(), 'POST', { days: days.value })
    copied.value = false
    await loadKeys()
  })
}

async function revoke() {
  const key = pendingRevoke.value
  if (!key) return
  await keyAction(async () => {
    await props.api('/api-keys/' + key.id + '/revoke', 'POST')
    if (issued.value?.id === key.id) issued.value = undefined
    pendingRevoke.value = undefined
    await loadKeys()
  })
}

function close() {
  if (busy.value) return
  issued.value = undefined
  pendingRevoke.value = undefined
  mode.value = null
}

async function copyKey() {
  if (!issued.value) return
  try {
    await copyText(issued.value.secret)
    copied.value = true
  } catch {
    copied.value = false
  }
}

onMounted(() => load())
</script>

<template>
  <div class="page-heading">
    <div><h1>主体与凭证</h1><p>管理 Agent 身份及独立、可撤销的 API Key。</p></div>
    <button v-if="canWrite" type="button" class="primary" @click="createForm"><Plus :size="17" /> 新建 Agent</button>
  </div>
  <section class="panel">
    <div class="panel-heading"><h2>租户主体</h2></div>
    <p v-if="error" class="error panel-message" role="alert">{{ error }}</p>
    <div v-if="subjects.length" class="scroll-table">
      <table><thead><tr><th>主体</th><th>角色</th><th>状态</th><th>操作</th></tr></thead>
        <tbody><tr v-for="subject in subjects" :key="subject.slug">
          <td><div class="subject-cell"><span class="table-icon"><UserRound :size="18" /></span>
            <div><strong>{{ subject.name }}</strong><small class="block muted mono">{{ subject.slug }}</small></div></div></td>
          <td><span class="pill" data-state="DRAFT">{{ roleNames[subject.role] }}</span></td>
          <td><span class="pill" :data-state="subject.enabled ? 'ACTIVE' : 'SUSPENDED'">{{ subject.enabled ? '启用' : '停用' }}</span></td>
          <td><div v-if="canWrite && subject.role === 'AGENT'" class="row-actions">
            <button type="button" class="text-button" @click="openKeys(subject)"><KeyRound :size="15" /> 管理凭证</button>
            <button type="button" class="text-button" @click="openIdentity(subject)">管理身份</button>
          </div><span v-else class="muted">—</span></td>
        </tr></tbody>
      </table>
    </div>
    <div v-else class="empty"><UsersRound :size="25" /><h3>{{ loading ? '正在加载主体…' : '暂无主体' }}</h3></div>
    <div v-if="next" class="panel-footer"><button class="secondary" type="button" :disabled="loading" @click="load(true)">加载更多主体</button></div>
  </section>
  <Modal v-if="mode === 'subject'" title="新建 Agent" @close="close">
    <form class="form-stack" @submit.prevent="create">
      <label>Agent 名称<input v-model.trim="form.name" required maxlength="120" /></label>
      <label>Agent 标识<input v-model.trim="form.slug" required pattern="[a-z][a-z0-9\-]{2,62}" maxlength="63" /></label>
      <p v-if="modalError" class="error" role="alert">{{ modalError }}</p>
      <div class="form-actions"><button type="button" class="secondary" :disabled="busy" @click="close">取消</button><button class="primary" :disabled="busy">创建 Agent</button></div>
    </form>
  </Modal>
  <Modal v-if="mode === 'keys'" :title="`凭证 · ${activeSubject?.name}`" @close="close">
    <form class="inline-form" @submit.prevent="issue">
      <label>有效期（天）<input v-model.number="days" type="number" min="1" max="90" required /></label>
      <button class="primary" :disabled="busy"><Plus :size="16" /> 签发新凭证</button>
    </form>
    <div v-if="issued" class="issued-key">
      <label>新 API Key（仅显示一次）<div class="copy-field">
        <input readonly :value="issued.secret" aria-label="新 API Key" />
        <button type="button" class="icon-button" aria-label="复制新 API Key" @click="copyKey"><Copy :size="17" /></button>
      </div></label>
      <small v-if="copied" role="status">已复制</small>
    </div>
    <p v-if="modalError" class="error" role="alert">{{ modalError }}</p>
    <p v-if="!keys.length && !busy" class="inline-empty">此 Agent 尚无凭证。</p>
    <ul v-if="keys.length" class="compact-list keys-list">
      <li v-for="key in keys" :key="key.id">
        <div><code>{{ key.id.slice(0, 12) }}…</code><span class="block muted">有效至 {{ timeLabel(key.expiresAt) }} UTC</span></div>
        <span v-if="key.revokedAt">已撤销</span>
        <span v-else-if="new Date(key.expiresAt).getTime() <= Date.now()">已过期</span>
        <button v-else type="button" class="danger-text" :disabled="busy" @click="pendingRevoke = key">撤销</button>
      </li>
    </ul>
    <p v-if="pendingRevoke" class="error" role="status">确认撤销凭证 {{ pendingRevoke.id.slice(0, 12) }}…？此后使用它的新请求会被拒绝。</p>
    <div class="form-actions">
      <button v-if="nextKey" type="button" class="secondary" :disabled="busy" @click="keyAction(() => loadKeys(true))">加载更多凭证</button>
      <button v-if="pendingRevoke" type="button" class="secondary" :disabled="busy" @click="pendingRevoke = undefined">取消撤销</button>
      <button v-if="pendingRevoke" type="button" class="danger" :disabled="busy" @click="revoke">确认撤销</button>
      <button v-else type="button" class="secondary" :disabled="busy" @click="close">关闭</button>
    </div>
  </Modal>
  <Modal v-if="mode === 'identity'" :title="`身份 · ${activeSubject?.name}`" @close="close">
    <div class="form-stack">
      <form class="form-stack" @submit.prevent="toggleSubject">
        <label>状态变更理由<input v-model.trim="statusReason" maxlength="400" required /></label>
        <button class="secondary fit" :disabled="busy || !statusReason">{{ activeSubject?.enabled ? '停用 Agent' : '恢复 Agent' }}</button>
      </form>
      <form v-if="issuers.length" class="form-stack" @submit.prevent="changeIdentity(true)">
        <label>企业签发方<select v-model="issuer" required @change="managedWorkload = false"><option v-for="profile in issuers" :key="profile.issuer">{{ profile.issuer }}</option></select></label>
        <label v-if="allowsManagedWorkloads" class="check-label">
          <input v-model="managedWorkload" type="checkbox" /> 登记 Octop 工作负载
        </label>
        <p v-if="managedWorkload" class="muted">填入 Octop 显示的客户端 ID。网关会实时核验该客户端。</p>
        <label>{{ managedWorkload ? 'Octop 客户端 ID' : '外部主体 (sub)' }}<input v-model.trim="externalSubject" maxlength="255" required /></label>
        <div class="form-actions">
          <button type="button" class="secondary" :disabled="busy || !externalSubject" @click="changeIdentity(false)">解除绑定</button>
          <button class="primary" :disabled="busy || !externalSubject">绑定身份</button>
        </div>
      </form>
      <section class="form-stack" aria-label="已登记的 Octop 工作负载">
        <h3>已登记的 Octop 工作负载</h3>
        <p v-if="!workloadRegistrations.length && !busy" class="inline-empty">此 Agent 暂无托管登记。</p>
        <ul v-if="workloadRegistrations.length" class="compact-list keys-list">
          <li v-for="registration in workloadRegistrations" :key="registration.id">
            <div>
              <code v-if="registration.clientId">{{ registration.clientId }}</code>
              <span v-else>升级前登记 <code>{{ registration.id }}</code></span>
              <small v-if="registration.issuer" class="block muted"><code>{{ registration.issuer }}</code></small>
            </div>
            <button type="button" class="danger-text" :disabled="busy"
              @click="pendingUnbind = registration">解除登记</button>
          </li>
        </ul>
        <button v-if="nextRegistration" type="button" class="secondary fit" :disabled="busy"
          @click="keyAction(() => loadRegistrations(true))">加载更多登记</button>
        <div v-if="pendingUnbind" class="form-stack">
          <p role="status" class="error">确认解除 <code>{{ pendingUnbind.clientId ?? pendingUnbind.id }}</code>
            的绑定？该工作负载后续将无法使用此 Agent 访问服务。</p>
          <div class="form-actions">
            <button type="button" class="secondary" :disabled="busy" @click="pendingUnbind = undefined">取消</button>
            <button type="button" class="danger" :disabled="busy" @click="unbindWorkload">确认解除登记</button>
          </div>
        </div>
      </section>
      <p v-if="identityNotice" class="success" role="status">{{ identityNotice }}</p>
      <p v-if="modalError" class="error" role="alert">{{ modalError }}</p>
    </div>
  </Modal>
</template>
