<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { Boxes, LockKeyhole } from '@lucide/vue'
import { type Api, describeError } from '../api'
import ConnectorImpactDialog from '../components/ConnectorImpactDialog.vue'
import type { Operation } from '../types'

const props = defineProps<{ api: Api }>()
const emit = defineEmits<{ open: [service: string] }>()
const operations = ref<Operation[]>([])
const showImpact = ref(false)
const error = ref('')
const loading = ref(true)
onMounted(async () => {
  try {
    operations.value = await props.api<Operation[]>('/operations')
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    loading.value = false
  }
})
</script>

<template>
  <div class="page-heading">
    <div><h1>后端操作</h1><p>当前租户可以绑定的预登记业务操作。</p></div>
    <button type="button" class="secondary" @click="showImpact = true">检查目录影响</button>
  </div>
  <p v-if="error" class="error" role="alert">{{ error }}</p>
  <div v-if="operations.length" class="operation-grid">
    <article v-for="operation in operations" :key="operation.key" class="panel operation-card">
      <div class="operation-heading"><div class="stat-icon"><Boxes :size="22" /></div><span class="pill" :data-state="operation.approvalRequired ? 'CANDIDATE' : 'ACTIVE'">
        <LockKeyhole :size="13" /> {{ operation.approvalRequired ? 'POST · 需审批' : 'GET · 只读' }}</span></div>
      <h2>{{ operation.title }}</h2><code>{{ operation.key }}</code>
      <dl><dt>输入字段</dt><dd class="chips"><code>asset_id</code><code v-for="arg in operation.queryArguments" :key="arg">{{ arg }}</code></dd>
        <dt v-if="operation.approvalRequired">审批参数</dt>
        <dd v-if="operation.approvalRequired" class="chips"><code>request_key</code><code v-for="arg in operation.bodyArguments" :key="arg">{{ arg }}</code></dd>
        <dt>结果白名单</dt><dd class="chips"><code v-for="field in operation.outputFields" :key="field">{{ field }}</code></dd></dl>
    </article>
  </div>
  <section v-else class="panel empty"><Boxes :size="25" /><h3>{{ loading ? '正在加载…' : '无可用操作' }}</h3></section>
  <ConnectorImpactDialog v-if="showImpact" :api="api" @close="showImpact = false" @open="emit('open', $event)" />
</template>
