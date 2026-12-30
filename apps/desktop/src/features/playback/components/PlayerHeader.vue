<script setup lang="ts">
import WindowButtons from '@/components/WindowButtons.vue'
import { PictureInPicture2, ArrowUpLeft, ArrowLeft, ChartNoAxesColumn, ListVideo } from 'lucide-vue-next'
import { usePlaybackUi } from '../composables/playbackContext'

const ui=usePlaybackUi('header')
const {
  t,leave,title,failure,changing,ready,miniLabel,switchMini,mini,shortcuts,panel,loopStart,sleepMode,
  showPanel,full,headerVisible
}=ui
</script>

<template>
  <Transition name="controls">
    <header v-show="headerVisible" class="row">
      <div class="row now-playing">
        <button data-testid="back" :aria-label="t('back')" @click="leave"><ArrowLeft/></button>
        <strong class="cut" data-tauri-drag-region>{{title}}</strong>
      </div>
      <div class="spacer drag-space" data-tauri-drag-region></div>
      <div v-if="!failure" class="row player-tools">
        <button data-testid="mini-window" :disabled="changing || !ready" :data-tip="miniLabel+' · P'" :aria-label="miniLabel" @click="switchMini"><ArrowUpLeft v-if="mini"/><PictureInPicture2 v-else/></button>
        <button v-if="!mini" :ref="ui.contentsButton" data-testid="contents" :aria-label="t('contents')" :data-key="shortcuts.contents" :aria-pressed="panel==='contents'||loopStart!==undefined||sleepMode!=='off'" @click="showPanel('contents')"><ListVideo/></button>
        <button v-if="!mini" data-testid="stats" :aria-label="t('stats')" :data-tip="t('stats')+' · I / ⇧ I'" :aria-pressed="panel==='stats'" @click="showPanel('stats')"><ChartNoAxesColumn/></button>
      </div>
      <WindowButtons v-if="!full && !mini"/>
    </header>
  </Transition>
</template>
