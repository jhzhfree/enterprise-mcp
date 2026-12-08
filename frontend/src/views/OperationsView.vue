<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { Boxes, LockKeyhole } from '@lucide/vue'
import { type Api, ApiError, describeError } from '../api'
import ConnectorImpactDialog from '../components/ConnectorImpactDialog.vue'
import Modal from '../components/Modal.vue'
import type { BusinessConnection, Operation } from '../types'

const props = defineProps<{ api: Api; canManage: boolean }>()
const emit = defineEmits<{ open: [service: string] }>()
const operations = ref<Operation[]>([])
const connections = ref<BusinessConnection[]>([])
const selected = ref<BusinessConnection>()
const showImpact = ref(false)
const error = ref('')
const changeError = ref('')
const loading = ref(true)
const saving = ref(false)
const stageNames = { TEST: '测试', PRODUCTION: '生产' } as const

async function load() {
  try {
    const [registered, states] = await Promise.all([
      props.api<Operation[]>('/operations'),
      props.api<BusinessConnection[]>('/business-connections'),
    ])
    operations.value = registered
    connections.value = states
    error.value = ''
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    loading.value = false
  }
}

function openState(connection: BusinessConnection) {
  changeError.value = ''
  selected.value = connection
}

async function changeState(connection: BusinessConnection) {
  saving.value = true
  changeError.value = ''
  try {
    const updated = await props.api<BusinessConnection>(`/business-connections/${connection.key}/state`, 'PUT', {
      enabled: !connection.enabled,
      expectedEpoch: connection.epoch,
    })
    connections.value = connections.value.map(item => item.key === updated.key ? updated : item)
    selected.value = undefined
  } catch (failure) {
    if (failure instanceof ApiError && failure.status === 409) {
      selected.value = undefined
      await load()
      if (!error.value) error.value = '连接状态已更新。请核对当前状态后重试。'
    } else {
      changeError.value = describeError(failure)
    }
  } finally {
    saving.value = false
  }
}

onMounted(load)
</script>

<template>
  <div class="page-heading">
    <div><h1>后端操作</h1><p>当前租户可以绑定的预登记业务操作。</p></div>
    <button type="button" class="secondary" @click="showImpact = true">检查目录影响</button>
  </div>
  <p v-if="error" class="error" role="alert">{{ error }}</p>
  <div class="form-stack">
    <section v-if="connections.length" class="panel" aria-labelledby="business-connections-heading">
      <div class="panel-heading"><h2 id="business-connections-heading">业务系统连接</h2></div>
      <div class="scroll-table"><table>
        <thead><tr><th>系统</th><th>连接</th><th>环境</th><th>账号方式</th><th>状态</th><th v-if="canManage">操作</th></tr></thead>
        <tbody><tr v-for="connection in connections" :key="connection.key">
          <td>{{ connection.systemName }}</td><td><code>{{ connection.key }}</code></td>
          <td>{{ stageNames[connection.environment] }}</td>
          <td>{{ connection.accountMode === 'EMPLOYEE_DELEGATION' ? '员工委托' : '固定账号' }}</td>
          <td><span class="pill" :data-state="connection.enabled ? 'ACTIVE' : 'SUSPENDED'">{{ connection.enabled ? '已启用' : '已停用' }}</span></td>
          <td v-if="canManage"><button type="button" class="secondary" @click="openState(connection)">{{ connection.enabled ? '停用' : '恢复' }}</button></td>
        </tr></tbody>
      </table></div>
    </section>
    <div v-if="operations.length" class="operation-grid">
      <article v-for="operation in operations" :key="operation.key" class="panel operation-card">
        <div class="operation-heading"><div class="stat-icon"><Boxes :size="22" /></div><span class="pill" :data-state="operation.approvalRequired ? 'CANDIDATE' : 'ACTIVE'">
          <LockKeyhole :size="13" /> {{ operation.approvalRequired ? 'POST · 需审批' : 'GET · 只读' }}</span></div>
        <h2>{{ operation.title }}</h2><code>{{ operation.key }}</code>
        <dl><dt>输入字段</dt><dd class="chips"><code>asset_id</code><code v-for="arg in operation.queryArguments" :key="arg">{{ arg }}</code></dd>
          <dt v-if="operation.connection">业务连接</dt>
          <dd v-if="operation.connection"><code>{{ operation.connection.key }}</code> · {{ stageNames[operation.connection.environment] }}</dd>
          <dt v-if="operation.approvalRequired">审批参数</dt>
          <dd v-if="operation.approvalRequired" class="chips"><code>request_key</code><code v-for="arg in operation.bodyArguments" :key="arg">{{ arg }}</code></dd>
          <dt>结果白名单</dt><dd class="chips"><code v-for="field in operation.outputFields" :key="field">{{ field }}</code></dd></dl>
      </article>
    </div>
    <section v-else class="panel empty"><Boxes :size="25" /><h3>{{ loading ? '正在加载…' : '无可用操作' }}</h3></section>
  </div>
  <Modal v-if="selected" :title="selected.enabled ? '停用业务连接' : '恢复业务连接'" @close="!saving && (selected = undefined)">
    <div class="form-stack">
      <p>{{ selected.systemName }} · {{ stageNames[selected.environment] }} · <code>{{ selected.key }}</code></p>
      <p v-if="selected.enabled" class="muted">停用将阻止新调用，并使此连接尚未执行的审批失效。</p>
      <p v-if="changeError" class="error" role="alert">{{ changeError }}</p>
      <div class="form-actions">
        <button type="button" class="secondary" :disabled="saving" @click="selected = undefined">取消</button>
        <button type="button" class="primary" :disabled="saving" @click="changeState(selected)">{{ selected.enabled ? '确认停用' : '确认恢复' }}</button>
      </div>
    </div>
  </Modal>
  <ConnectorImpactDialog v-if="showImpact" :api="api" @close="showImpact = false" @open="emit('open', $event)" />
</template>
