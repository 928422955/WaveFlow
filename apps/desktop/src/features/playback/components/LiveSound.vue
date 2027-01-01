<script setup lang="ts">
import { computed } from 'vue'
import { RotateCcw } from 'lucide-vue-next'
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import { usePlaybackUi } from '../composables/playbackContext'
import { presets } from '@/shared/media/equalizer'

const {t,sound,audition,soundProfile,menuOpen,adjustmentFailed}=usePlaybackUi('audio')
const options=computed(()=>[...Object.keys(presets),...(sound.value.preset==='custom'?['custom']:[])].map(value=>({value,label:t('eq_'+value)})))
</script>

<template>
  <template v-if="!sound.bypass">
    <div class="row"><small class="spacer">{{t('equalizer')}}</small>
      <ChoiceMenu test-id="live-eq" :label="t('equalizer')" :model-value="sound.preset" :options="options"
        @opened="menuOpen=$event" @update:model-value="audition({preset:$event})"/>
    </div>
    <label v-if="soundProfile!=='level'" class="row playback-switch">
      <span class="spacer">{{t('trackGain')}}</span>
      <input type="checkbox" role="switch" data-testid="live-gain" :checked="sound.gain" @change="audition({gain:!sound.gain})"/>
    </label>
  </template>
  <label class="row playback-switch">
    <span class="spacer">{{t('compareOriginal')}}</span>
    <input type="checkbox" role="switch" data-testid="sound-bypass" :checked="sound.bypass" @change="audition({bypass:!sound.bypass})"/>
  </label>
  <button data-testid="sound-defaults" @click="audition(null)"><RotateCcw/>{{t('useDefaults')}}</button>
  <small v-if="adjustmentFailed" role="status">{{t('adjustError')}}</small>
</template>
