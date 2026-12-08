<script setup lang="ts">
import { computed, ref } from 'vue'
import { Activity, ArrowRight, Boxes, ClipboardCheck, GitBranch, KeyRound, Layers3, LogOut, Radio, ScrollText, ShieldCheck, ShieldOff } from '@lucide/vue'
import { apiWith, describeError } from './api'
import type { Actor } from './types'
import { roleNames } from './types'
import AuditView from './views/AuditView.vue'
import OperationsView from './views/OperationsView.vue'
import RevocationsView from './views/RevocationsView.vue'
import ServicesView from './views/ServicesView.vue'
import ServiceView from './views/ServiceView.vue'
import SubjectsView from './views/SubjectsView.vue'
import WriteQueueView from './views/WriteQueueView.vue'

const actor = ref<Actor>()
const bearer = ref('')
const entry = ref('')
const loginError = ref('')
const signingIn = ref(false)
const current = ref<'services' | 'operations' | 'subjects' | 'writeQueue' | 'revocations' | 'audit'>('services')
const selectedService = ref('')
const auditRequest = ref('')
const api = computed(() => apiWith(bearer.value))
const menu = [
  { id: 'services', label: 'MCP 服务', icon: Layers3 },
  { id: 'operations', label: '后端操作', icon: Boxes },
  { id: 'subjects', label: '主体与凭证', icon: KeyRound },
  { id: 'writeQueue', label: '跨服务审批', icon: ClipboardCheck },
  { id: 'revocations', label: 'ERP 撤权', icon: ShieldOff },
  { id: 'audit', label: '审计日志', icon: ScrollText },
] as const
const visibleMenu = computed(() => menu.filter(item => {
  if (item.id === 'writeQueue') return actor.value?.role === 'REVIEWER'
  if (item.id === 'revocations') return actor.value?.role === 'REVIEWER' || actor.value?.role === 'AUDITOR'
  return true
}))

async function signIn() {
  loginError.value = ''
  signingIn.value = true
  try {
    const key = entry.value.trim()
    actor.value = await apiWith(key)<Actor>('/session')
    bearer.value = key
    entry.value = ''
    current.value = 'services'
    selectedService.value = ''
    auditRequest.value = ''
  } catch (error) {
    loginError.value = describeError(error)
  } finally {
    signingIn.value = false
  }
}

function signOut() {
  actor.value = undefined
  bearer.value = ''
}

function navigate(view: typeof current.value) {
  selectedService.value = ''
  auditRequest.value = ''
  current.value = view
}

function openAudit(requestId: string) {
  navigate('audit')
  auditRequest.value = requestId
}

function openService(slug: string) {
  navigate('services')
  selectedService.value = slug
}
</script>

<template>
  <div v-if="!actor" class="login-shell">
    <section class="login-story">
      <div class="brand">
        <div class="brand-mark"><Layers3 :size="23" :stroke-width="1.8" /></div>
        <span>Enterprise MCP</span>
      </div>
      <div class="story-content">
        <h1>企业 MCP<br />发布管理平台</h1>
        <p>将受控的业务能力发布给获授权的 Agent。</p>
        <div class="story-steps">
          <div><Boxes :size="19" /> 配置能力</div>
          <ArrowRight :size="16" />
          <div><ShieldCheck :size="19" /> 审核发布</div>
          <ArrowRight :size="16" />
          <div><Activity :size="19" /> 追溯调用</div>
        </div>
      </div>
      <div class="story-footer"><Radio :size="16" /> Legacy Streamable HTTP <span>·</span> MCP 2025-11-25</div>
    </section>
    <main class="login-main">
      <form class="login-form" @submit.prevent="signIn">
        <div class="login-icon"><KeyRound :size="24" /></div>
        <h2>登录控制台</h2>
        <p class="muted">输入管理 API Key 或企业身份提供方签发的管理访问令牌。</p>
        <label>管理 API Key 或访问令牌
          <input v-model="entry" type="password" autocomplete="off" spellcheck="false" required placeholder="emp_…" />
        </label>
        <p v-if="loginError" class="error" role="alert">{{ loginError }}</p>
        <button class="primary" :disabled="signingIn">{{ signingIn ? '正在验证…' : '登录' }} <ArrowRight :size="17" /></button>
      </form>
    </main>
  </div>
  <div v-else class="shell">
    <aside class="sidebar">
      <button class="brand" type="button" @click="navigate('services')">
        <div class="brand-mark"><Layers3 :size="23" :stroke-width="1.8" /></div>
        <span>Enterprise MCP<small>发布管理平台</small></span>
      </button>
      <div class="nav-section">工作区</div>
      <nav aria-label="控制台导航">
        <button v-for="item in visibleMenu" :key="item.id" type="button" :class="{ 'nav-active': current === item.id }"
          :aria-current="current === item.id ? 'page' : undefined" @click="navigate(item.id)">
          <component :is="item.icon" :size="18" />{{ item.label }}
        </button>
      </nav>
      <div class="sidebar-footer">
        <GitBranch :size="16" /> <span>Legacy · 2025-11-25</span>
      </div>
    </aside>
    <div class="workspace">
      <header class="topbar">
        <div class="topbar-context"><span class="tenant-dot"></span><span>租户</span><strong>{{ actor.tenant }}</strong></div>
        <div class="topbar-account">
          <div class="avatar">{{ actor.displayName.slice(0, 1).toUpperCase() }}</div>
          <div><strong>{{ actor.displayName }}</strong><small v-if="actor.displayName !== roleNames[actor.role]">{{ roleNames[actor.role] }}</small></div>
          <button class="icon-button" type="button" aria-label="退出登录" title="退出登录" @click="signOut"><LogOut :size="18" /></button>
        </div>
      </header>
      <main class="content">
        <ServiceView v-if="current === 'services' && selectedService" :key="selectedService" :slug="selectedService"
          :api="api" :actor="actor" @back="selectedService = ''" />
        <ServicesView v-else-if="current === 'services'" :api="api" :can-write="actor.role === 'AUTHOR'" @open="openService" />
        <OperationsView v-else-if="current === 'operations'" :api="api" :can-manage="actor.role === 'REVIEWER'" @open="openService" />
        <SubjectsView v-else-if="current === 'subjects'" :api="api" :can-write="actor.role === 'AUTHOR'" />
        <WriteQueueView v-else-if="current === 'writeQueue' && actor.role === 'REVIEWER'" :api="api" />
        <RevocationsView v-else-if="current === 'revocations'" :api="api" :can-reconcile="actor.role === 'REVIEWER'" @audit="openAudit" />
        <AuditView v-else :key="auditRequest" :api="api" :initial-request-id="auditRequest" />
      </main>
    </div>
  </div>
</template>
