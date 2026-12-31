<script setup lang="ts">
import { ref, watch } from 'vue'
import WindowButtons from '@/components/WindowButtons.vue'
import { PictureInPicture2, ArrowUpLeft, ArrowLeft, ChartNoAxesColumn, ListVideo } from 'lucide-vue-next'
import { usePlaybackUi } from '../composables/playbackContext'

const ui=usePlaybackUi('header')
const {
  t,leave,title,failure,changing,ready,miniLabel,switchMini,mini,shortcuts,panel,loopStart,sleepMode,
  showPanel,full,headerVisible
}=ui
const localTime=ref('')

/** 按本机整分钟刷新；顶栏隐藏时停表，重新显示或唤醒时立即校时。 */
watch([headerVisible,mini],([visible,small],_,cleanup)=>{
  if (!visible || small) {
    return
  }
  let timer:number
  /** 每次重新计算下一分钟边界，避免定时器累积漂移。 */
  function refresh() {
    window.clearTimeout(timer)
    const now=new Date()
    localTime.value=now.toTimeString().slice(0,5)
    timer=window.setTimeout(refresh,60000-now.getTime()%60000)
  }
  refresh()
  window.addEventListener('focus',refresh)
  document.addEventListener('visibilitychange',refresh)
  cleanup(()=>{
    window.clearTimeout(timer)
    window.removeEventListener('focus',refresh)
    document.removeEventListener('visibilitychange',refresh)
  })
},{immediate:true})
</script>

<template>
  <Transition name="controls">
    <header v-show="headerVisible" class="row">
      <div class="row now-playing">
        <button data-testid="back" :aria-label="t('back')" @click="leave"><ArrowLeft/></button>
        <strong class="cut" data-tauri-drag-region>{{title}}</strong>
      </div>
      <div class="spacer drag-space" data-tauri-drag-region></div>
      <time v-if="!mini" class="player-clock" data-testid="player-clock" :datetime="localTime" data-tauri-drag-region>{{localTime}}</time>
      <div v-if="!failure" class="row player-tools">
        <button data-testid="mini-window" :disabled="changing || !ready" :data-tip="miniLabel+' · P'" :aria-label="miniLabel" @click="switchMini"><ArrowUpLeft v-if="mini"/><PictureInPicture2 v-else/></button>
        <button v-if="!mini" :ref="ui.contentsButton" data-testid="contents" :aria-label="t('contents')" :data-key="shortcuts.contents" :aria-pressed="panel==='contents'||loopStart!==undefined||sleepMode!=='off'" @click="showPanel('contents')"><ListVideo/></button>
        <button v-if="!mini" data-testid="stats" :aria-label="t('stats')" :data-tip="t('stats')+' · I / ⇧ I'" :aria-pressed="panel==='stats'" @click="showPanel('stats')"><ChartNoAxesColumn/></button>
      </div>
      <WindowButtons v-if="!full && !mini"/>
    </header>
  </Transition>
</template>
