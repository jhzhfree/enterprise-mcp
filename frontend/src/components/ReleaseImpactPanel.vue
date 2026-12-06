<script setup lang="ts">
import { computed } from 'vue'
import { Download } from '@lucide/vue'
import { downloadJson } from '../api'
import { type ImpactReason, type ImpactSeverity, type ReleaseImpact, kindNames } from '../types'

const props = defineProps<{ impact: ReleaseImpact }>()
const breaking = computed(() => props.impact.changes.filter(change => change.severity === 'BREAKING').length)
const review = computed(() => props.impact.changes.filter(change => change.severity === 'REVIEW').length)
const labels: Record<ImpactSeverity, string> = { BREAKING: '可能中断调用', REVIEW: '需复核', COMPATIBLE: '兼容变更' }
const tones: Record<ImpactSeverity, string> = { BREAKING: 'REJECTED', REVIEW: 'CANDIDATE', COMPATIBLE: 'ACTIVE' }
const reasons: Record<ImpactReason, string> = {
  CAPABILITY_ADDED: '新增能力',
  CAPABILITY_REMOVED: '移除能力',
  INPUT_REMOVED: '移除输入字段',
  INPUT_REQUIRED: '增加必填输入',
  INPUT_NARROWED: '输入约束可能收紧',
  INPUT_OPTIONAL_ADDED: '新增可选输入',
  INPUT_DEFAULT_CHANGED: '输入默认值变更',
  OUTPUT_ADDED: '新增旧契约未声明的输出',
  OUTPUT_REMOVED: '移除输出字段',
  OUTPUT_OPTIONAL: '必填输出改为可选',
  OUTPUT_WIDENED: '输出可能超出旧约束',
  OUTPUT_REQUIRED: '可选输出改为必填',
  OUTPUT_NARROWED: '输出验证约束收紧',
  BINDING_CHANGED: '后端操作绑定变更',
  CONTENT_CHANGED: '资源或提示词内容变更',
  DEFINITION_UPDATED: '更新定义',
}

function download() {
  const { service, target } = props.impact
  downloadJson(`enterprise-mcp-impact-${service}-${target.version}.json`, props.impact)
}
</script>

<template>
  <section class="impact-panel" aria-labelledby="release-impact-title">
    <div class="split-heading">
      <div>
        <h3 id="release-impact-title">发布影响</h3>
        <p class="muted impact-context">{{ impact.baseline ? impact.baseline.version + ' → ' + impact.target.version : '首次发布 ' + impact.target.version }}</p>
      </div>
      <button type="button" class="secondary" @click="download"><Download :size="16" /> 下载影响报告</button>
    </div>
    <p v-if="breaking" class="error">{{ breaking }} 项能力变更可能中断现有调用。</p>
    <p v-if="review" class="muted">{{ review }} 项能力变更需要复核。</p>
    <p v-if="impact.instructionsChanged" class="muted">服务指令有变更，联调时请核对客户端行为。</p>
    <div v-if="impact.unavailableTargets.length" class="error">
      <p>目标版本的操作绑定已失效。</p>
      <ul class="impact-reasons">
        <li v-for="capability in impact.unavailableTargets" :key="capability.kind + ':' + capability.key"><code>{{ capability.key }}</code></li>
      </ul>
    </div>
    <details v-if="impact.changes.length" :open="breaking > 0 || review > 0">
      <summary>查看 {{ impact.changes.length }} 项能力变更</summary>
      <ul class="impact-list">
        <li v-for="change in impact.changes" :key="change.kind + ':' + change.key">
          <div class="toolbar"><code>{{ change.key }}</code><span class="muted">{{ kindNames[change.kind] }}</span>
            <span class="pill" :data-state="tones[change.severity]">{{ labels[change.severity] }}</span>
            <span class="muted">{{ change.grantedAgents }} 个已授权 Agent</span>
          </div>
          <ul class="impact-reasons">
            <li v-for="finding in change.findings" :key="finding.reason + ':' + finding.field">
              {{ reasons[finding.reason] }} <code v-if="finding.field">{{ finding.field }}</code>
            </li>
          </ul>
        </li>
      </ul>
    </details>
    <p v-else class="muted">能力定义一致。</p>
  </section>
</template>

<style scoped>
.impact-panel { display: grid; gap: 10px; border-block: 1px solid var(--line); padding-block: 14px; }
.impact-context { font-size: .82rem; }
.impact-panel summary { color: var(--accent); cursor: pointer; font-size: .87rem; }
.impact-list { display: grid; gap: 12px; list-style: none; padding: 0; margin: 10px 0 0; }
.impact-list > li { border-bottom: 1px solid var(--line); padding-bottom: 8px; font-size: .83rem; }
.impact-reasons { margin: 5px 0 0; padding-inline-start: 19px; }
</style>
