<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { X } from '@lucide/vue'

defineProps<{ title: string }>()
const emit = defineEmits<{ close: [] }>()
const dialog = ref<HTMLDialogElement>()
onMounted(() => dialog.value?.showModal())
</script>

<template>
  <dialog ref="dialog" class="modal" aria-labelledby="dialog-title" @cancel.prevent="emit('close')">
    <div class="modal-heading">
      <h2 id="dialog-title">{{ title }}</h2>
      <button class="icon-button" type="button" aria-label="关闭" @click="emit('close')"><X :size="20" /></button>
    </div>
    <slot />
  </dialog>
</template>
