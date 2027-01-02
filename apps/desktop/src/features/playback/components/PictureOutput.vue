<script setup lang="ts">
import { computed } from 'vue'
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import { usePlaybackUi } from '../composables/playbackContext'

const {looks,state,t,menuOpen,hdrOptions,sdr,transferOptions,sdrTransfer,adjust}=usePlaybackUi('picture')
const {tone,choices}=looks
const mappings=computed(()=>choices.value.map(value=>({value,label:value==='auto'?t('followSystem'):value==='bt.2390'?'BT.2390':'Spline'})))
</script>

<template>
  <ChoiceMenu test-id="hdr" :options="hdrOptions" :model-value="sdr?'sdr':'auto'" :label="t('hdrMode')" @opened="menuOpen=$event" @update:model-value="adjust('sdr',$event==='sdr')">
    <span class="spacer">{{t('hdrMode')}}</span>
  </ChoiceMenu>
  <ChoiceMenu v-if="state?.renderer?.startsWith('gpu')" test-id="tone-mapping" :label="t('studio.tone')" :model-value="tone" :options="mappings" @opened="menuOpen=$event" @update:model-value="looks.changeTone">
    <span class="spacer">{{t('studio.tone')}}</span>
  </ChoiceMenu>
  <ChoiceMenu test-id="sdr-transfer" :options="transferOptions" :model-value="sdrTransfer" :label="t('sdrTransfer')" @opened="menuOpen=$event" @update:model-value="adjust('sdrTransfer',$event)">
    <span class="spacer">{{t('sdrTransfer')}}</span>
  </ChoiceMenu>
</template>
