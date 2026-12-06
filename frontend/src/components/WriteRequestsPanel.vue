<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ClipboardCheck, RefreshCw } from '@lucide/vue'
import { type Api, describeError } from '../api'
import { type Page, type Service, type WriteRequest, timeLabel, writeStateNames, writeStateTone } from '../types'
import WriteRequestDialog from './WriteRequestDialog.vue'

const props = defineProps<{ api: Api; service: Service; reviewer: boolean }>()
const path = '/services/' + encodeURIComponent(props.service.slug) + '/write-requests'
const items = ref<WriteRequest[]>([])
const cursor = ref<string | null>(null)
const selectedId = ref('')
const notice = ref('')
const error = ref('')
const loading = ref(false)

async function load(append = false) {
  error.value = ''
  loading.value = true
  try {
    const after = append && cursor.value ? '?before=' + encodeURIComponent(cursor.value) : ''
    const page = await props.api<Page<WriteRequest>>(path + after)
    items.value = append ? [...items.value, ...page.items] : page.items
    cursor.value = page.nextCursor
  } catch (failure) {
    error.value = describeError(failure)
  } finally {
    loading.value = false
  }
}

function inspect(id: string) {
  notice.value = ''
  selectedId.value = id
}

async function changed(message: string) {
  selectedId.value = ''
  notice.value = message
  await load()
}

onMounted(() => load())
</script>

<template>
  <section class="panel">
    <div class="panel-heading">
      <div><h2>业务审批</h2><p>核对 Agent 的目标与参数，审批写入或记录外部对账结果。</p></div>
      <button type="button" class="secondary" :disabled="loading" @click="load()"><RefreshCw :size="16" /> 刷新</button>
    </div>
    <p v-if="notice" class="success panel-message" role="status">{{ notice }}</p>
    <p v-if="error" class="error panel-message" role="alert">{{ error }}</p>
    <div v-if="items.length" class="scroll-table">
      <table>
        <thead><tr><th>工具 / 请求</th><th>提交主体</th><th>状态</th><th>申请时间 (UTC)</th><th>操作</th></tr></thead>
        <tbody><tr v-for="item in items" :key="item.id">
          <td><strong>{{ item.tool }}</strong><code class="block muted">{{ item.id }}</code></td>
          <td>{{ item.subject }}</td>
          <td><span class="pill" :data-state="writeStateTone(item.state)">{{ writeStateNames[item.state] }}</span></td>
          <td>{{ timeLabel(item.createdAt) }}</td>
          <td><button type="button" class="text-button" :disabled="loading" @click="inspect(item.id)">打开申请</button></td>
        </tr></tbody>
      </table>
    </div>
    <div v-else class="empty"><ClipboardCheck :size="25" /><h3>{{ loading ? '正在加载…' : '暂无业务申请' }}</h3></div>
    <div v-if="cursor" class="panel-footer"><button type="button" class="secondary" :disabled="loading" @click="load(true)">加载更早申请</button></div>
  </section>
  <WriteRequestDialog v-if="selectedId" :api="api" :service="service.slug" :request-id="selectedId" :reviewer="reviewer"
    @close="selectedId = ''" @changed="changed" />
</template>
