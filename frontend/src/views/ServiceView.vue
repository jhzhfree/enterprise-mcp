<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ArrowLeft, CheckCircle2, ClipboardCheck, Copy, FilePenLine, GitCommitHorizontal, Link, Plug, Radio, ShieldCheck } from '@lucide/vue'
import { type Api, copyText, describeError } from '../api'
import { type Actor, type Capability, type Features, type FrozenRelease, type Operation, type Service, type TestReport, kindNames, statusNames, timeLabel } from '../types'
import DraftEditor from '../components/DraftEditor.vue'
import ReleasePanel from '../components/ReleasePanel.vue'
import AccessPanel from '../components/AccessPanel.vue'
import IntegrationPanel from '../components/IntegrationPanel.vue'
import WriteRequestsPanel from '../components/WriteRequestsPanel.vue'

const props = defineProps<{ api: Api; actor: Actor; slug: string }>()
const emit = defineEmits<{ back: [] }>()
const path = '/services/' + encodeURIComponent(props.slug)
const tabs = [
  { id: 'overview', title: '概览', icon: Radio },
  { id: 'integration', title: '软件接入', icon: Plug },
  { id: 'draft', title: '能力草稿', icon: FilePenLine },
  { id: 'release', title: '发布管理', icon: GitCommitHorizontal },
  { id: 'access', title: '访问授权', icon: ShieldCheck },
  { id: 'writes', title: '业务审批', icon: ClipboardCheck },
] as const
const selected = ref<(typeof tabs)[number]['id']>('overview')
const service = ref<Service>()
const operations = ref<Operation[]>([])
const features = ref<Features>({ modern: false, publicOrigin: '' })
const report = ref<TestReport | null>(null)
const active = ref<FrozenRelease>()
const loading = ref(true)
const error = ref('')
const copied = ref('')
const endpointBase = computed(() => `${features.value.publicOrigin || location.origin}/mcp/${props.actor.tenant}/${props.slug}`)
const endpoints = computed(() => features.value.modern ? ['legacy', 'modern'] : ['legacy'])
const activeCapabilities = computed(() => active.value?.manifest.draft.capabilities ?? [])
const grantCapabilities = computed(() => {
  const capabilities = new Map<string, Capability>()
  for (const item of [...activeCapabilities.value, ...(service.value?.draft.capabilities ?? [])]) {
    capabilities.set(item.kind + ':' + item.key, item)
  }
  return [...capabilities.values()]
})

async function load() {
  loading.value = true
  error.value = ''
  try {
    const [current, available, latest, flags] = await Promise.all([
      props.api<Service>(path),
      props.api<Operation[]>('/operations'),
      props.api<TestReport | null>(path + '/tests/latest'),
      props.api<Features>('/features'),
    ])
    const snapshot = current.activeReleaseId
      ? await props.api<FrozenRelease>(path + '/releases/' + current.activeReleaseId)
      : undefined
    service.value = current
    operations.value = available
    features.value = flags
    report.value = latest
    active.value = snapshot
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    loading.value = false
  }
}

function onSaved(updated: Service) {
  service.value = updated
  report.value = null
}

async function copyEndpoint(protocol: string) {
  try {
    await copyText(endpointBase.value + '/' + protocol)
    copied.value = protocol
  } catch {
    copied.value = ''
  }
}

onMounted(load)
</script>

<template>
  <button type="button" class="back-link" @click="emit('back')"><ArrowLeft :size="16" /> MCP 服务</button>
  <p v-if="error" class="error" role="alert">{{ error }}</p>
  <p v-if="loading && !service" class="muted">正在加载服务…</p>
  <template v-if="service">
    <div class="page-heading detail-heading">
      <div>
        <div class="heading-row"><h1>{{ service.draft.name }}</h1><span class="pill" :data-state="service.status">{{ statusNames[service.status] }}</span></div>
        <p><code>{{ service.slug }}</code><span v-if="service.draft.description" class="dot-sep">·</span>{{ service.draft.description }}</p>
      </div>
    </div>
    <nav class="tabs" aria-label="服务管理">
      <button v-for="tab in tabs" :key="tab.id" type="button" :class="{ 'tab-active': selected === tab.id }"
        :aria-current="selected === tab.id ? 'page' : undefined" @click="selected = tab.id">
        <component :is="tab.icon" :size="17" />{{ tab.title }}
      </button>
    </nav>
    <div v-if="selected === 'overview'" class="details-grid">
      <section class="panel pad">
        <div class="section-heading"><div class="stat-icon green"><Link :size="21" /></div><div><h2>连接信息</h2><p>Streamable HTTP</p></div></div>
        <dl class="detail-list">
          <div><dt>活动版本</dt><dd class="mono">{{ service.activeVersion ?? '尚未发布' }}</dd></div>
          <div><dt>协议版本</dt><dd class="mono">2025-11-25<span v-if="features.modern"> / 2026-07-28</span></dd></div>
          <div><dt>认证方式</dt><dd>Agent 凭证</dd></div>
          <div><dt>激活序号</dt><dd>{{ service.activationEpoch }}</dd></div>
        </dl>
        <label v-for="protocol in endpoints" :key="protocol">{{ protocol === 'legacy' ? 'Legacy MCP 端点' : 'Modern MCP 端点' }}
          <span class="copy-field">
            <input readonly :value="endpointBase + '/' + protocol" />
            <button type="button" class="icon-button" :aria-label="'复制 ' + protocol + ' 端点'" @click="copyEndpoint(protocol)">
              <CheckCircle2 v-if="copied === protocol" :size="18" /><Copy v-else :size="18" />
            </button>
          </span>
        </label>
      </section>
      <section class="panel pad">
        <div class="section-heading"><div class="stat-icon blue"><GitCommitHorizontal :size="21" /></div><div><h2>活动能力</h2><p>{{ activeCapabilities.length }} 项 · 更新于 {{ timeLabel(service.updatedAt) }} UTC</p></div></div>
        <ul v-if="activeCapabilities.length" class="compact-list">
          <li v-for="cap in activeCapabilities" :key="cap.kind + ':' + cap.key"><strong>{{ cap.title }}</strong><span>{{ kindNames[cap.kind] }}</span></li>
        </ul>
        <div v-else class="inline-empty">验证草稿并激活审核通过的版本后，Agent 才能发现能力。</div>
        <button type="button" class="secondary" @click="selected = 'release'">查看发布管理</button>
      </section>
    </div>
    <IntegrationPanel v-else-if="selected === 'integration'" :slug="service.slug" :endpoint-base="endpointBase"
      :modern="features.modern" :active="!!service.activeReleaseId && !service.suspended" />
    <DraftEditor v-else-if="selected === 'draft'" :key="service.draftVersion" :api="api" :service="service" :operations="operations"
      :report="report" :can-write="actor.role === 'AUTHOR'" @saved="onSaved" @tested="report = $event" />
    <ReleasePanel v-else-if="selected === 'release'" :api="api" :actor="actor" :service="service" :report="report"
      :active="active" @changed="load" @open-draft="selected = 'draft'" />
    <AccessPanel v-else-if="selected === 'access'" :api="api" :service="service" :capabilities="grantCapabilities"
      :operations="operations" :can-write="actor.role === 'AUTHOR'" />
    <WriteRequestsPanel v-else :api="api" :service="service" :reviewer="actor.role === 'REVIEWER'" />
  </template>
</template>
