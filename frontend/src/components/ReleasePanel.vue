<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { CheckCircle2, CirclePause, ClipboardCheck, GitBranch, History, Rocket, ShieldCheck } from '@lucide/vue'
import { type Api, describeError } from '../api'
import { type Actor, type FrozenRelease, type Release, type Service, type TestReport, kindNames, timeLabel } from '../types'
import Modal from './Modal.vue'

const props = defineProps<{
  api: Api; actor: Actor; service: Service; report: TestReport | null; active?: FrozenRelease
}>()
const emit = defineEmits<{ changed: []; 'open-draft': [] }>()
const path = '/services/' + encodeURIComponent(props.service.slug)
const items = ref<Release[]>([])
const loading = ref(true)
const error = ref('')
const notice = ref('')
const busy = ref(false)
const dialog = ref<'freeze' | 'review' | 'activate' | 'rollback' | 'suspend' | 'inspect' | null>(null)
const selection = ref<Release>()
const snapshot = ref<FrozenRelease>()
const evidence = ref<TestReport>()
const version = ref('1.0.0')
const note = ref('')
const formError = ref('')
const titles = { freeze: '冻结发布候选', review: '审核候选版本', activate: '激活已批准版本', rollback: '回滚历史版本',
  suspend: '变更运行状态', inspect: '查看版本快照' } as const
const reasonLabel = computed(() => dialog.value === 'freeze' ? '变更摘要' : dialog.value === 'review' ? '审核意见' : '操作理由')
const reportMatches = computed(() => props.report?.passed && props.report.draftVersion === props.service.draftVersion)
const changes = computed(() => {
  const old = new Map(props.active?.manifest.draft.capabilities.map(cap => [cap.kind + ':' + cap.key, cap]) ?? [])
  const next = snapshot.value?.manifest.draft.capabilities ?? []
  const list = next.flatMap(cap => {
    const id = cap.kind + ':' + cap.key
    const baseline = old.get(id)
    old.delete(id)
    if (!baseline) return [{ id, key: cap.key, kind: cap.kind, status: '新增' }]
    if (JSON.stringify(baseline) !== JSON.stringify(cap)) return [{ id, key: cap.key, kind: cap.kind, status: '修改' }]
    return []
  })
  for (const [id, cap] of old) list.push({ id, key: cap.key, kind: cap.kind, status: '移除' })
  return list
})

async function load() {
  error.value = ''
  loading.value = true
  try {
    items.value = await props.api<Release[]>(path + '/releases')
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    loading.value = false
  }
}

async function open(mode: NonNullable<typeof dialog.value>, release?: Release) {
  selection.value = release
  snapshot.value = undefined
  evidence.value = undefined
  formError.value = ''
  note.value = ''
  dialog.value = mode
  if (release && (mode === 'review' || mode === 'inspect')) {
    busy.value = true
    try {
      const [details, report] = await Promise.all([
        props.api<FrozenRelease>(path + '/releases/' + release.id),
        props.api<TestReport>(path + '/tests/' + release.reportId),
      ])
      snapshot.value = details
      evidence.value = report
    } catch (failure) {
      formError.value = describeError(failure)
    } finally {
      busy.value = false
    }
  }
}

async function apply(approve?: boolean) {
  if (busy.value) return
  busy.value = true
  formError.value = ''
  try {
    const release = selection.value
    const releasePath = path + '/releases/' + release?.id
    const expectedEpoch = props.service.activationEpoch
    switch (dialog.value) {
      case 'freeze':
        await props.api(path + '/releases', 'POST', {
          version: version.value, reportId: props.report?.id, expectedDraftVersion: props.service.draftVersion,
          expectedEpoch, summary: note.value,
        })
        notice.value = '候选已冻结，可由发布审核人审批。'
        break
      case 'review':
        await props.api(releasePath + '/review', 'POST', { manifestHash: release?.manifestHash, approve, note: note.value })
        notice.value = approve ? '审核已通过。' : '候选已驳回。'
        break
      case 'activate':
        await props.api(releasePath + '/activate', 'POST', { manifestHash: release?.manifestHash, expectedEpoch })
        notice.value = '版本已激活。'
        break
      case 'rollback':
        await props.api(path + '/rollback', 'POST', { releaseId: release?.id, expectedEpoch, reason: note.value })
        notice.value = '已回滚到历史版本。'
        break
      case 'suspend':
        await props.api(path + '/suspension', 'PUT', { suspended: !props.service.suspended, reason: note.value })
        notice.value = props.service.suspended ? '服务已恢复。' : '服务已停用。'
        break
    }
    dialog.value = null
    emit('changed')
    await load()
  } catch (failure) {
    formError.value = describeError(failure)
  } finally {
    busy.value = false
  }
}

function state(release: Release) {
  if (release.id === props.service.activeReleaseId) return '活动版本'
  return { CANDIDATE: '待审核', APPROVED: '已批准', REJECTED: '已驳回' }[release.state]
}

onMounted(load)
</script>

<template>
  <div class="stack">
    <div class="release-steps panel" aria-label="发布流程">
      <div><span class="stat-icon"><ClipboardCheck :size="18" /></span><strong>模拟测试</strong></div>
      <div><span class="stat-icon blue"><GitBranch :size="18" /></span><strong>冻结候选</strong></div>
      <div><span class="stat-icon amber"><ShieldCheck :size="18" /></span><strong>独立审核</strong></div>
      <div><span class="stat-icon green"><Rocket :size="18" /></span><strong>激活发布</strong></div>
    </div>
    <section class="panel">
      <div class="panel-heading">
        <div><h2>版本记录</h2><p>当前活动版本 {{ service.activeVersion ?? '—' }} · 激活序号 {{ service.activationEpoch }}</p></div>
        <div class="toolbar">
          <button v-if="actor.role === 'AUTHOR'" type="button" class="primary" :disabled="!reportMatches" @click="open('freeze')"><GitBranch :size="16" /> 冻结候选</button>
          <button v-if="actor.role === 'REVIEWER' && service.activeReleaseId" type="button" class="secondary"
            @click="open('suspend')"><CirclePause :size="17" /> {{ service.suspended ? '恢复服务' : '停用服务' }}</button>
        </div>
      </div>
      <div v-if="actor.role === 'AUTHOR' && !reportMatches" class="panel-message muted">冻结版本需要当前草稿的通过报告。
        <button type="button" class="text-button" @click="emit('open-draft')">前往能力草稿</button></div>
      <p v-if="notice" class="success panel-message" role="status">{{ notice }}</p>
      <p v-if="error" class="error panel-message" role="alert">{{ error }}</p>
      <div v-if="items.length" class="scroll-table">
        <table>
          <thead><tr><th>版本 / 变更摘要</th><th>状态</th><th>提交 / 审核</th><th>创建时间 (UTC)</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-for="release in items" :key="release.id">
              <td><div class="strong mono">{{ release.version }}</div><small class="muted">{{ release.summary }}</small></td>
              <td><span class="pill" :data-state="release.id === service.activeReleaseId ? 'ACTIVE' : release.state">{{ state(release) }}</span></td>
              <td><span>{{ release.author }}</span><small class="block muted">{{ release.reviewer ?? '—' }}</small></td>
              <td class="muted">{{ timeLabel(release.createdAt) }}</td>
              <td><div class="row-actions">
                <button type="button" class="text-button" @click="open('inspect', release)">详情</button>
                <button v-if="actor.role === 'REVIEWER' && release.state === 'CANDIDATE'" type="button" class="text-button" @click="open('review', release)">审核</button>
                <button v-if="actor.role === 'AUTHOR' && release.state === 'APPROVED' && release.baseEpoch === service.activationEpoch"
                  type="button" class="text-button" @click="open('activate', release)">激活</button>
                <button v-if="actor.role === 'REVIEWER' && release.activatedBefore && release.id !== service.activeReleaseId"
                  type="button" class="text-button" @click="open('rollback', release)">回滚</button>
              </div></td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-else class="empty"><History :size="25" /><h3>{{ loading ? '正在加载版本…' : '暂无发布版本' }}</h3></div>
    </section>
  </div>
  <Modal v-if="dialog" :title="titles[dialog]" @close="!busy && (dialog = null)">
    <form class="form-stack" @submit.prevent="apply(dialog === 'review' ? true : undefined)">
      <label v-if="dialog === 'freeze'">版本号<input v-model.trim="version" required placeholder="1.0.0" /></label>
      <div v-if="selection" class="snapshot-meta"><strong class="mono">{{ selection.version }}</strong><span>{{ selection.summary }}</span></div>
      <template v-if="snapshot && (dialog === 'review' || dialog === 'inspect')">
        <div><small class="muted">Manifest SHA-256</small><code class="hash">{{ snapshot.release.manifestHash }}</code></div>
        <div class="test-status"><CheckCircle2 :size="17" /> {{ evidence?.cases.length }} 项模拟测试 · {{ evidence?.passed ? '通过' : '失败' }}</div>
        <div v-if="changes.length"><h3>相对活动版本的能力变更</h3><ul class="compact-list">
          <li v-for="change in changes" :key="change.id"><code>{{ change.key }}</code><span>{{ kindNames[change.kind] }} · {{ change.status }}</span></li>
        </ul></div>
        <details class="snapshot-json"><summary>查看冻结配置</summary><pre>{{ JSON.stringify(snapshot.manifest.draft, null, 2) }}</pre></details>
        <p v-if="selection?.reviewNote" class="muted">{{ selection.reviewNote }}</p>
      </template>
      <p v-if="dialog === 'activate'" class="muted">激活后，获授权 Agent 的新请求将读取此版本。</p>
      <p v-if="dialog === 'rollback'" class="muted">回滚会切换活动快照，现有授权与停用状态继续生效。</p>
      <p v-if="dialog === 'suspend'" class="muted">{{ service.suspended ? '恢复后将按现有授权接受新请求。' : '停用后，服务拒绝新请求。' }}</p>
      <label v-if="dialog !== 'inspect' && dialog !== 'activate'">{{ reasonLabel }}<textarea v-model.trim="note" required maxlength="400" rows="3" /></label>
      <p v-if="formError" class="error" role="alert">{{ formError }}</p>
      <div class="form-actions">
        <button type="button" class="secondary" :disabled="busy" @click="dialog = null">{{ dialog === 'inspect' ? '关闭' : '取消' }}</button>
        <button v-if="dialog === 'review'" type="button" class="secondary" :disabled="busy || !note || !evidence" @click="apply(false)">驳回</button>
        <button v-if="dialog !== 'inspect'" class="primary" :disabled="busy || (dialog === 'review' && (!evidence || !note))">
          {{ busy ? '处理中…' : dialog === 'review' ? '批准' : dialog === 'freeze' ? '创建候选' : '确认' }}
        </button>
      </div>
    </form>
  </Modal>
</template>
