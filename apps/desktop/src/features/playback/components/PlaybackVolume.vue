<script setup lang="ts">
import PlaybackTimecode from './PlaybackTimecode.vue'
import { Volume2, VolumeX } from 'lucide-vue-next'
import { usePlaybackUi } from '../composables/playbackContext'

const ui=usePlaybackUi('volume')
const {
  timeline,chapters,activeChapter,t,state,shortcuts,action,value
}=ui
</script>

<template>
  <div class="row sound">
    <PlaybackTimecode :timeline="timeline" :chapter="chapters[activeChapter]?.title"/>
    <button data-testid="mute" :aria-label="t(state?.muted?'unmute':'mute')" :data-key="shortcuts.mute" :aria-pressed="state?.muted" @click="action('mute',!state?.muted)"><VolumeX v-if="state?.muted"/><Volume2 v-else/></button>
    <small v-if="state?.bitstream">{{t('output_bitstream')}}</small>
    <input v-else type="range" data-testid="volume" :aria-label="t('volume')" :value="state?.volume" :style="{'--volume':(state?.volume??0)+'%'}" @input="action('volume',value($event))"/>
  </div>
</template>
