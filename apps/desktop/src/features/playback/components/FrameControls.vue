<script setup lang="ts">
import { ref } from 'vue'
import PictureStyles from './PictureStyles.vue'
import { ChevronRight, RotateCw, RotateCcw } from 'lucide-vue-next'
import { usePlaybackUi } from '../composables/playbackContext'
import { initialFrame } from '../model/framing'

const {framing,t}=usePlaybackUi('picture')
const {frame,update,zoom}=framing
const expanded=ref(false)
const edges=['cropX','cropY'] as const
</script>

<template>
  <button data-testid="frame-options" :aria-expanded="expanded" @click="expanded=!expanded">
    <span class="spacer">{{t('frameOptions')}}</span><ChevronRight :style="{rotate:expanded?'90deg':'0deg'}"/>
  </button>
  <div v-if="expanded" class="frame-controls">
    <label>{{t('frameZoom')}}<output>{{Math.round(frame.zoom*100)}}%</output>
      <input type="range" min="100" max="400" step="5" data-testid="frame-zoom" :value="frame.zoom*100"
        @input="zoom(($event.target as HTMLInputElement).valueAsNumber/100)"/>
    </label>
    <label v-for="key in edges" :key="key">{{t(key)}}<output>{{frame[key]}}%</output>
      <input type="range" min="0" max="25" :data-testid="key" :value="frame[key]"
        @input="update({...frame,[key]:($event.target as HTMLInputElement).valueAsNumber,panX:0,panY:0})"/>
    </label>
    <button data-testid="frame-rotate" @click="update({...frame,rotate:(frame.rotate+90)%360,panX:0,panY:0})">
      <RotateCw/><span class="spacer">{{t('rotateVideo')}}</span>{{frame.rotate}}°
    </button>
    <button data-testid="frame-reset" @click="update(initialFrame())"><RotateCcw/>{{t('useDefaults')}}</button>
    <PictureStyles framing/>
  </div>
</template>

<style scoped>
.frame-controls label { display: grid; grid-template-columns: 1fr auto; gap: 5px; padding: 6px 10px; font-size: 13px }
.frame-controls input { grid-column: 1/-1; width: 100%; accent-color: var(--accent) }
.frame-controls output { font-variant-numeric: tabular-nums; color: var(--muted) }
</style>
