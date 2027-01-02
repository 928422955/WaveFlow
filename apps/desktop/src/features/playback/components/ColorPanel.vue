<script setup lang="ts">
import { usePlaybackUi } from '../composables/playbackContext'
import PictureSlider from './PictureSlider.vue'

const {t,adjustments,colors,submitControl}=usePlaybackUi('picture')
</script>

<template>
  <div class="style-pane picture-sliders">
    <PictureSlider v-for="key in adjustments" :key="key" :label="t(key)" :test-id="key"
      :min="-100" :max="100" :value="colors[key]" @change="submitControl(key,$event)"/>
  </div>
</template>
