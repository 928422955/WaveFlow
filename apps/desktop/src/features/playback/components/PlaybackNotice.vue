<script setup lang="ts">
import { computed, onBeforeUnmount, shallowRef, watch, type Component } from 'vue'
import { Captions, MonitorPlay, AudioLines } from 'lucide-vue-next'
import { useI18n } from 'vue-i18n'

const props=defineProps<{belowHeader:boolean,dragging?:'video'|'subtitle'|'audio'}>()
const {t}=useI18n()
const transient=shallowRef<{icon:Component,label:string,value:string}>()
const current=computed(()=>{
  if (!props.dragging) {
    return transient.value
  }
  if (props.dragging==='audio') {
    return {icon:AudioLines,label:t('addAudioFile'),value:''}
  }
  const subtitle=props.dragging==='subtitle'
  return {icon:subtitle?Captions:MonitorPlay,label:t(subtitle?'dropSubtitle':'dropSwitch'),value:''}
})
watch(()=>props.dragging,kind=>{
  if (kind) {
    clear()
  }
})
let timer:number|undefined

/** 切片或离开时取消旧提示，不让定时器跨播放会话生效。 */
function clear() {
  window.clearTimeout(timer)
  transient.value=undefined
}

/** 连按只替换内容并延长可见时间，不重播入场动画或叠加提示。 */
function show(icon:Component,label:string,value='') {
  window.clearTimeout(timer)
  transient.value={icon,label,value}
  timer=window.setTimeout(clear,1500)
}

defineExpose({show,clear})
onBeforeUnmount(clear)
</script>

<template>
  <div role="status" aria-atomic="true" class="feedback" :class="{below:belowHeader}">
    <Transition name="notice">
      <div v-if="current" class="notice" data-testid="playback-notice">
        <component :is="current.icon" aria-hidden="true"/>
        <span class="cut">{{current.label}}</span>
        <strong v-if="current.value" class="cut">{{current.value}}</strong>
      </div>
    </Transition>
  </div>
</template>

<style scoped>
.feedback { position: absolute; z-index: 2; top: 16px; left: var(--edge); max-width: min(380px,calc(100% - 2 * var(--edge))); pointer-events: none }
.feedback.below { top: 64px }
.mini .feedback.below { top: 52px }
.notice { display: flex; align-items: center; gap: 8px; padding: 9px 14px; border-radius: 18px; color: #fff; background: #161619e6; box-shadow: var(--rim),0 4px 18px #0003; backdrop-filter: var(--frost); font-size: 13px; font-variant-numeric: tabular-nums }
.notice svg { flex: none; width: 16px; height: 16px; color: var(--accent) }
.notice strong { font-weight: 500 }
.notice span:not(:last-child) { color: #fffb }
@media (prefers-reduced-motion: no-preference) {
  .notice-enter-active,.notice-leave-active { transition: opacity .15s,transform .22s var(--ease) }
  .notice-enter-from,.notice-leave-to { opacity: 0; transform: translateY(-4px) }
}
</style>
