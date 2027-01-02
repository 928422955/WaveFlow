<script setup lang="ts">
import { RotateCw } from 'lucide-vue-next'
import { usePlaybackUi } from '../composables/playbackContext'
import PictureSlider from './PictureSlider.vue'

const {framing,t,state,looks}=usePlaybackUi('picture')
const {frame,update,zoom}=framing
const {busy,automatic}=looks
const edges=['cropX','cropY'] as const
</script>

<template>
  <div class="style-pane picture-sliders">
    <PictureSlider :label="t('frameZoom')" :min="100" :max="400" :step="5" test-id="frame-zoom"
      :value="Math.round(frame.zoom*100)" unit="%" @change="zoom($event/100)"/>
    <PictureSlider v-for="key in edges" :key="key" :label="t(key)" :min="0" :max="25" :test-id="key"
      :value="frame[key]" unit="%" @change="update({...frame,[key]:$event,panX:0,panY:0})"/>
  </div>
  <button data-testid="frame-rotate" @click="update({...frame,rotate:(frame.rotate+90)%360,panX:0,panY:0})">
    <span class="spacer">{{t('rotateVideo')}}</span>{{frame.rotate}}°<RotateCw/>
  </button>
  <template v-if="state && !state.network && state.duration>=5 && !state.sourceRotation">
    <label class="row playback-switch">
      <span class="spacer">{{t('cinemaTools.auto')}}</span>
      <input type="checkbox" role="switch" :checked="automatic" @change="looks.toggleAuto"/>
    </label>
    <button :disabled="busy" data-testid="detect-bars" @click="looks.detect">{{t(busy?'loading':'studio.detect')}}</button>
  </template>
</template>
