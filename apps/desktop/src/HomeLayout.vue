<script setup lang="ts">
import { ref } from 'vue'
import { ArrowDown, ArrowUp, ChevronRight, Eye, EyeOff, SlidersHorizontal, X } from 'lucide-vue-next'
import { useI18n } from 'vue-i18n'
import { homeLayout, type HomeLayout } from './discovery'

const props=defineProps<{unified:boolean,settings?:boolean}>()
const layout=defineModel<HomeLayout>({required:true})
const dialog=ref<HTMLDialogElement>()
const {t}=useI18n()

/** 移动一格并保留键盘焦点，边界操作不写偏好。 */
function shift(index:number,step:number) {
  const order=layout.value.order.slice()
  const target=index+step
  if (target<0 || target>=order.length) {
    return
  }
  order.splice(target,0,...order.splice(index,1))
  layout.value={...layout.value,order}
}

/** 至少保留一个栏目；隐藏不删除内容。 */
function toggle(name:string) {
  const {order,hidden}=layout.value
  const next=hidden.includes(name)?hidden.filter(entry=>entry!==name):[...hidden,name]
  if (next.length<order.length) {
    layout.value={order,hidden:next}
  }
}
</script>

<template>
  <button v-if="settings" class="pref-link" data-testid="settings-layout" @click="dialog?.showModal()">{{t('settings.customize')}}<ChevronRight/></button>
  <button v-else data-testid="home-layout" :aria-label="t('editHome')" :data-tip="t('editHome')" @click="dialog?.showModal()"><SlidersHorizontal/></button>
  <Teleport to="body">
    <dialog ref="dialog" class="home-layout" aria-labelledby="layout-title" data-testid="layout-editor">
      <header class="row">
        <h2 id="layout-title">{{t('editHome')}}</h2>
        <button :aria-label="t('close')" @click="dialog?.close()"><X/></button>
      </header>
      <TransitionGroup tag="div" name="layout" class="layout-rows">
        <div v-for="(name,index) in layout.order" :key="name" class="row">
          <button :aria-pressed="!layout.hidden.includes(name)" :data-testid="'toggle-'+name"
            :disabled="!layout.hidden.includes(name) && layout.hidden.length===layout.order.length-1" @click="toggle(name)">
            <EyeOff v-if="layout.hidden.includes(name)"/><Eye v-else/>{{t(name)}}
          </button>
          <button :aria-label="t('moveShelfUp',{name:t(name)})" :data-testid="'up-'+name" :disabled="!index" @click="shift(index,-1)"><ArrowUp/></button>
          <button :aria-label="t('moveShelfDown',{name:t(name)})" :data-testid="'down-'+name" :disabled="index===layout.order.length-1" @click="shift(index,1)"><ArrowDown/></button>
        </div>
      </TransitionGroup>
      <button data-testid="reset-layout" @click="layout=homeLayout(props.unified)">{{t('restoreLayout')}}</button>
    </dialog>
  </Teleport>
</template>

<style scoped>
.home-layout { width: min(380px,80vw); padding: 18px; background: var(--menu) }
.home-layout h2 { font-size: 17px; margin-left: 10px }
.layout-rows { max-height: 55vh; overflow-y: auto; margin: 12px 0 }
.layout-rows .row { gap: 3px }
.home-layout button { padding: 9px; font-size: 14px; background: transparent }
.home-layout button:hover:not(:disabled) { background: #ffffff10 }
.layout-rows button:first-child { flex: 1; justify-content: start }
.layout-rows button[aria-pressed=false] { color: var(--muted) }
.layout-rows button[aria-pressed=true] svg,.home-layout>button { color: var(--accent) }
@media (prefers-reduced-motion: no-preference) {
  .layout-move { transition: transform .2s var(--ease) }
}
</style>
