<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ArrowLeft, CheckCircle2, Copy, FilePenLine, GitCommitHorizontal, Link, Radio, ShieldCheck } from '@lucide/vue'
import { type Api, copyText, describeError } from '../api'
import { type Actor, type Capability, type FrozenRelease, type Operation, type Service, type TestReport, kindNames, statusNames, timeLabel } from '../types'
import DraftEditor from '../components/DraftEditor.vue'
import ReleasePanel from '../components/ReleasePanel.vue'
import AccessPanel from '../components/AccessPanel.vue'

const props = defineProps<{ api: Api; actor: Actor; slug: string }>()
const emit = defineEmits<{ back: [] }>()
const path = '/services/' + encodeURIComponent(props.slug)
const tabs = [
  { id: 'overview', title: '概览', icon: Radio },
  { id: 'draft', title: '能力草稿', icon: FilePenLine },
  { id: 'release', title: '发布管理', icon: GitCommitHorizontal },
  { id: 'access', title: '访问授权', icon: ShieldCheck },
] as const
const selected = ref<(typeof tabs)[number]['id']>('overview')
const service = ref<Service>()
const operations = ref<Operation[]>([])
const report = ref<TestReport | null>(null)
const active = ref<FrozenRelease>()
const loading = ref(true)
const error = ref('')
const copied = ref(false)
const endpoint = computed(() => `${location.origin}/mcp/${props.actor.tenant}/${props.slug}/legacy`)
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
    const [current, available, latest] = await Promise.all([
      props.api<Service>(path),
      props.api<Operation[]>('/operations'),
      props.api<TestReport | null>(path + '/tests/latest'),
    ])
    const snapshot = current.activeReleaseId
      ? await props.api<FrozenRelease>(path + '/releases/' + current.activeReleaseId)
      : undefined
    service.value = current
    operations.value = available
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

async function copyEndpoint() {
  try {
    await copyText(endpoint.value)
    copied.value = true
  } catch {
    copied.value = false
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
        <div class="section-heading"><div class="stat-icon green"><Link :size="21" /></div><div><h2>连接信息</h2><p>Legacy Streamable HTTP</p></div></div>
        <dl class="detail-list">
          <div><dt>活动版本</dt><dd class="mono">{{ service.activeVersion ?? '尚未发布' }}</dd></div>
          <div><dt>协议版本</dt><dd class="mono">2025-11-25</dd></div>
          <div><dt>认证方式</dt><dd>Agent API Key</dd></div>
          <div><dt>激活序号</dt><dd>{{ service.activationEpoch }}</dd></div>
        </dl>
        <label>MCP 端点
          <div class="copy-field">
            <input readonly :value="endpoint" aria-label="MCP 端点" />
            <button type="button" class="icon-button" aria-label="复制 MCP 端点" @click="copyEndpoint">
              <CheckCircle2 v-if="copied" :size="18" /><Copy v-else :size="18" />
            </button>
          </div>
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
    <DraftEditor v-else-if="selected === 'draft'" :key="service.draftVersion" :api="api" :service="service" :operations="operations"
      :report="report" :can-write="actor.role === 'AUTHOR'" @saved="onSaved" @tested="report = $event" />
    <ReleasePanel v-else-if="selected === 'release'" :api="api" :actor="actor" :service="service" :report="report"
      :active="active" @changed="load" @open-draft="selected = 'draft'" />
    <AccessPanel v-else :api="api" :service="service" :capabilities="grantCapabilities" :can-write="actor.role === 'AUTHOR'" />
  </template>
</template>
