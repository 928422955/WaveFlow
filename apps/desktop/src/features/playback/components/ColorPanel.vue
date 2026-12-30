<script setup lang="ts">
import { ArrowLeft, RotateCcw } from 'lucide-vue-next'
import { usePlaybackUi } from '../composables/playbackContext'

const ui=usePlaybackUi('color')
const {
  t,showColors,adjustments,colors,resetPicture,submitControl,value,adjustmentFailed
}=ui
</script>

<template>
  <div class="panel-head">
    <button :ref="ui.colorBack" data-testid="color-back" :aria-label="t('goBack')" @click="showColors(false)"><ArrowLeft/></button>
    <strong class="spacer">{{t('colorSettings')}}</strong>
    <button v-if="adjustments.some(key=>colors[key])" data-testid="reset-picture" :aria-label="t('resetPicture')" @click="resetPicture"><RotateCcw/></button>
  </div>
  <div class="panel-scroll style-pane color-adjustments">
    <label v-for="key in adjustments" :key="key">
      <span>{{t(key)}}</span><output>{{colors[key]}}</output>
      <input type="range" :data-testid="key" min="-100" max="100" :value="colors[key]" :style="{'--fill':(100+colors[key])/2+'%'}" @input="submitControl(key,value($event))"/>
    </label>
    <small v-if="adjustmentFailed" role="status">{{t('adjustError')}}</small>
  </div>
</template>

<style scoped>
.color-adjustments { padding: 10px 10px 2px; gap: 14px; animation: step-in .18s var(--ease) }
.color-adjustments label { display: grid; grid-template-columns: 1fr auto; align-items: center }
.color-adjustments input { grid-column: 1/-1; width: 100%; margin-inline: 0 }
.color-adjustments output { color: var(--muted); font-variant-numeric: tabular-nums }
</style>
