<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ArrowRight, Boxes, CirclePause, FilePenLine, Layers3, Plus, Radio, RefreshCw, Search } from '@lucide/vue'
import { type Api, describeError } from '../api'
import { type Page, type Service, type ServiceSummary, statusNames, timeLabel } from '../types'
import Modal from '../components/Modal.vue'

const props = defineProps<{ api: Api; canWrite: boolean }>()
const emit = defineEmits<{ open: [slug: string] }>()
const services = ref<ServiceSummary[]>([])
const cursor = ref<string | null>(null)
const search = ref('')
const error = ref('')
const loading = ref(true)
const creating = ref(false)
const saving = ref(false)
const formError = ref('')
const form = ref({ name: '', slug: '', description: '' })
const searchResults = computed(() => {
  const term = search.value.trim().toLowerCase()
  return services.value.filter(item => `${item.name} ${item.slug} ${item.description}`.toLowerCase().includes(term))
})
const active = computed(() => services.value.filter(item => item.status === 'ACTIVE').length)
const draft = computed(() => services.value.filter(item => item.status === 'DRAFT').length)
const paused = computed(() => services.value.filter(item => item.status === 'SUSPENDED').length)

async function load(append = false) {
  loading.value = true
  error.value = ''
  try {
    const after = append && cursor.value ? '?after=' + encodeURIComponent(cursor.value) : ''
    const page = await props.api<Page<ServiceSummary>>('/services' + after)
    services.value = append ? [...services.value, ...page.items] : page.items
    cursor.value = page.nextCursor
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    loading.value = false
  }
}

function begin() {
  form.value = { name: '', slug: '', description: '' }
  formError.value = ''
  creating.value = true
}

async function create() {
  formError.value = ''
  saving.value = true
  try {
    const service = await props.api<Service>('/services', 'POST', form.value)
    creating.value = false
    emit('open', service.slug)
  } catch (failure) {
    formError.value = describeError(failure)
  } finally {
    saving.value = false
  }
}

onMounted(() => load())
</script>

<template>
  <div class="page-heading">
    <div><h1>MCP 服务</h1><p>配置能力、发布服务，并管理 Agent 的访问范围。</p></div>
    <button v-if="canWrite" type="button" class="primary" @click="begin"><Plus :size="17" /> 新建服务</button>
  </div>
  <div class="stats-grid" aria-label="当前列表状态汇总">
    <div class="stat"><div class="stat-icon"><Layers3 :size="19" /></div><div><span>已加载服务</span><strong>{{ services.length }}</strong></div></div>
    <div class="stat"><div class="stat-icon green"><Radio :size="19" /></div><div><span>已上线</span><strong>{{ active }}</strong></div></div>
    <div class="stat"><div class="stat-icon blue"><FilePenLine :size="19" /></div><div><span>草稿</span><strong>{{ draft }}</strong></div></div>
    <div class="stat"><div class="stat-icon amber"><CirclePause :size="19" /></div><div><span>已停用</span><strong>{{ paused }}</strong></div></div>
  </div>
  <section class="panel">
    <div class="panel-heading">
      <h2>服务列表</h2>
      <div class="toolbar">
        <label class="search-field"><Search :size="16" /><input v-model="search" aria-label="筛选已加载服务" placeholder="筛选已加载服务" /></label>
        <button type="button" class="icon-button" aria-label="刷新服务列表" :disabled="loading" @click="load()"><RefreshCw :size="17" /></button>
      </div>
    </div>
    <p v-if="error" class="error panel-message" role="alert">{{ error }}</p>
    <div v-if="searchResults.length" class="scroll-table">
      <table>
        <thead><tr><th>服务</th><th>状态</th><th>活动版本</th><th>草稿能力</th><th>更新时间 (UTC)</th><th><span class="sr-only">打开</span></th></tr></thead>
        <tbody>
          <tr v-for="item in searchResults" :key="item.slug">
            <td><button type="button" class="service-link" @click="emit('open', item.slug)">
              <span class="table-icon"><Boxes :size="18" /></span>
              <span><strong>{{ item.name }}</strong><small>{{ item.slug }}</small></span>
            </button></td>
            <td><span class="pill" :data-state="item.status">{{ statusNames[item.status] }}</span></td>
            <td class="mono">{{ item.activeVersion ?? '—' }}</td>
            <td>{{ item.capabilityCount }}</td>
            <td class="muted">{{ timeLabel(item.updatedAt) }}</td>
            <td><button class="icon-button" type="button" :aria-label="'打开 ' + item.name" @click="emit('open', item.slug)"><ArrowRight :size="17" /></button></td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-else class="empty">
      <div class="empty-icon"><Layers3 :size="25" /></div>
      <h3>{{ loading ? '正在加载服务…' : search ? '没有匹配的服务' : '此租户还没有服务' }}</h3>
      <button v-if="!loading && !search && canWrite" class="secondary" type="button" @click="begin"><Plus :size="16" /> 新建服务</button>
    </div>
    <div v-if="cursor" class="panel-footer"><button type="button" class="secondary" :disabled="loading" @click="load(true)">加载更多服务</button></div>
  </section>
  <Modal v-if="creating" title="新建服务" @close="!saving && (creating = false)">
    <form class="form-stack" @submit.prevent="create">
      <label>服务名称<input v-model.trim="form.name" required maxlength="120" placeholder="资产巡检服务" /></label>
      <label>服务标识<input v-model.trim="form.slug" required pattern="[a-z][a-z0-9\-]{2,62}" maxlength="63" placeholder="asset-inspection" /></label>
      <label>描述<textarea v-model="form.description" rows="3" maxlength="400" /></label>
      <p v-if="formError" class="error" role="alert">{{ formError }}</p>
      <div class="form-actions"><button type="button" class="secondary" :disabled="saving" @click="creating = false">取消</button><button class="primary" :disabled="saving">创建草稿</button></div>
    </form>
  </Modal>
</template>
