<script setup lang="ts">
import { nextTick, ref } from 'vue'

const emit=defineEmits<{close:[];cancel:[event:Event]}>()
const visible=ref(false)
const element=ref<HTMLDialogElement>()

/** 等表单和自动聚焦项挂载后再打开原生对话框。 */
async function showModal() {
  if (visible.value) {
    return
  }
  visible.value=true
  await nextTick()
  element.value?.showModal()
}

/** 由原生对话框负责恢复焦点，收到关闭事件后再卸载内容。 */
function close() {
  element.value?.close()
}

defineExpose({showModal,close})
</script>

<template>
  <dialog v-if="visible" ref="element" @cancel="emit('cancel',$event)" @close="visible=false;emit('close')">
    <slot/>
  </dialog>
</template>
