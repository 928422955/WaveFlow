<script setup lang="ts">
import { TabsContent } from 'reka-ui'
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import { Check, ChevronRight } from 'lucide-vue-next'
import { usePlaybackUi } from '../composables/playbackContext'

const ui=usePlaybackUi('audio')
const {
  audio,selectedAudio,action,trackLabel,t,soundOptions,soundProfile,menuOpen,adjust,nightMode,
  editingDefaults,deviceOptions,device,channels,channelOptions,outputMode,modeOptions,adjustAudio,state,value
}=ui
</script>

<template>
  <TabsContent value="audio" class="track-entries">
    <div class="track-scroll">
    <button v-for="track in audio" :key="track.id" :data-testid="'audio-'+track.id" :aria-pressed="selectedAudio===track.id" @click="action('audio',track.id,true)">
      <span class="cut spacer">{{trackLabel(track,t('audio')+' '+track.id)}}</span>
      <small>{{[track.codec,track.channels?t('channelCount',{count:track.channels}):''].filter(Boolean).join(' · ')}}</small>
      <Check v-if="selectedAudio===track.id"/>
    </button>
    <div v-if="audio.length" class="row">
      <small class="spacer">{{t('soundProfile')}}</small>
      <ChoiceMenu test-id="sound-profile" :label="t('soundProfile')" :options="soundOptions" :model-value="soundProfile" @opened="menuOpen=$event" @update:model-value="adjust('soundProfile',$event)"/>
    </div>
    <label v-if="audio.length" class="row playback-switch night-mode">
      <span class="spacer">{{t('nightMode')}}<small>{{t('nightModeHelp')}}</small></span>
      <input type="checkbox" role="switch" data-testid="night-mode" :checked="nightMode" @click.prevent="adjust('nightMode',!nightMode)"/>
    </label>
    </div>
    <button class="row" data-testid="audio-defaults" @click="editingDefaults=true"><span class="spacer">{{t('playbackDefaults')}}</span><ChevronRight/></button>
    <div class="row"><small class="spacer">{{t('outputDevice')}}</small><ChoiceMenu test-id="audio-device" :options="deviceOptions" :label="t('outputDevice')" :model-value="device" @opened="menuOpen=$event" @update:model-value="adjust('audioDevice',$event)"/></div>
    <div v-if="device.startsWith('wasapi/')" class="row">
      <small class="spacer">{{t('outputMode')}}</small>
      <ChoiceMenu test-id="output-mode" :label="t('outputMode')" :model-value="outputMode" :options="modeOptions" @opened="menuOpen=$event" @update:model-value="adjust('mode',$event)"/>
    </div>
    <div class="row">
      <small class="spacer">{{t('channelMode')}}</small>
      <span v-if="soundProfile==='headphones'">{{t('stereo')}}</span>
      <ChoiceMenu v-else test-id="channels" :label="t('channelMode')" :model-value="channels" :options="channelOptions" @opened="menuOpen=$event" @update:model-value="adjust('channels',$event)"/>
    </div>
    <div class="row sound-delay">
      <label class="spacer" for="sound-offset">{{t('audioDelay')}}</label>
      <button data-testid="audio-minus" :aria-label="t('earlierAudio')" @click="adjustAudio((state?.audioDelay??0)-0.1)">−</button>
      <input id="sound-offset" type="number" min="-10" max="10" step="0.1" :value="state?.audioDelay" @change="adjustAudio(value($event))"/>
      <button data-testid="audio-plus" :aria-label="t('laterAudio')" @click="adjustAudio((state?.audioDelay??0)+0.1)">+</button>
    </div>
  </TabsContent>
</template>

<style scoped>
.sound-delay { gap: 3px; font-size: 13px }
.sound-delay input { width: 44px; border: 0; background: #ffffff0c; border-radius: 10px; text-align: center; padding: 6px; font-variant-numeric: tabular-nums }
.sound-delay input::-webkit-inner-spin-button { appearance: none }
</style>
