<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { emitTo } from '@tauri-apps/api/event'
import { getCurrentWindow } from '@tauri-apps/api/window'
import { Pause, Play, PictureInPicture2, X } from 'lucide-vue-next'

const {t,locale}=useI18n()
const paused=ref(false)
const active=ref(false)
let timer:number|undefined
let unsubscribe:(()=>void)|undefined

/** 小窗只发出操作意图，不直接读片库、建立播放会话或写入进度。 */
function command(action:'toggle'|'return'|'close'|'ready') {
  void emitTo('main','pip-command',action)
}

/** 鼠标静止后收起按钮，键盘聚焦时仍保留控件。 */
function wake() {
  active.value=true
  window.clearTimeout(timer)
  timer=window.setTimeout(()=>{active.value=false},1800)
}

/** 空格只触发一次；其余按键保留原生按钮的键盘行为。 */
function keydown(event:KeyboardEvent) {
  if (event.repeat || event.ctrlKey || event.altKey || event.metaKey) {
    return
  }
  switch (event.code) {
    case 'Escape':
    case 'KeyP':
      command('return')
      break
    case 'Space':
      event.preventDefault()
      command('toggle')
      break
  }
}

onMounted(async()=>{
  window.addEventListener('keydown',keydown)
  unsubscribe=await getCurrentWindow().listen<{paused:boolean;locale:string}>('pip-state',({payload})=>{
    paused.value=payload.paused
    locale.value=payload.locale
  })
  command('ready')
})
onBeforeUnmount(()=>{
  window.clearTimeout(timer)
  window.removeEventListener('keydown',keydown)
  unsubscribe?.()
})
</script>

<template>
  <main class="pip" data-tauri-drag-region :class="{active}" @pointermove="wake" @pointerleave="active=false">
    <button data-testid="pip-return" :aria-label="t('exitMini')" :title="t('exitMini')" @click="command('return')"><PictureInPicture2/></button>
    <button data-testid="pip-close" :aria-label="t('stop')" :title="t('stop')" @click="command('close')"><X/></button>
    <button class="toggle" data-testid="pip-toggle" :aria-label="t(paused?'continuePlay':'pause')" :title="t(paused?'continuePlay':'pause')" @click="command('toggle')">
      <component :is="paused?Play:Pause" fill="currentColor"/>
    </button>
  </main>
</template>

<style scoped>
:global(body:has(.pip)) { background: transparent }
:global(html:has(.pip)) { color-scheme: normal }
.pip { position: fixed; inset: 0; display: flex; justify-content: space-between; align-items: flex-start; padding: 10px; background: linear-gradient(#0008,transparent 35%,transparent 65%,#0007); opacity: 0; transition: opacity .16s ease }
.pip.active,.pip:has(:focus-visible) { opacity: 1 }
button { display: grid; place-items: center; width: 32px; height: 32px; border-radius: 50%; background: #14141491; color: white; transition: background .15s ease }
button:hover { background: #484848dc }
button svg { width: 18px; height: 18px; pointer-events: none }
.toggle { position: absolute; bottom: 12px; left: 50%; transform: translateX(-50%); width: 40px; height: 40px }
</style>
