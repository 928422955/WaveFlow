<script setup lang="ts">
import {computed,onBeforeUnmount} from 'vue'
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import {usePlaybackUi} from '../composables/playbackContext'
import {styles} from '../model/pictureStyle'
const {looks,state,t,menuOpen}=usePlaybackUi('picture')
const {tone,choices,preset,saved,seriesSaved,profile,busy,message}=looks
defineProps<{framing?:boolean}>()
onBeforeUnmount(()=>looks.compare(false))
function hold(event:PointerEvent){
  if(event.button!==0){return}
  ;(event.currentTarget as HTMLElement).setPointerCapture(event.pointerId)
  looks.compare(true)
}
const options=computed(()=>[...Object.keys(styles),...(preset.value==='custom'?['custom']:[])].map(value=>({value,label:t('studio.'+value)})))
const mappings=computed(()=>choices.value.map(value=>({value,label:value==='auto'?t('followSystem'):value==='bt.2390'?'BT.2390':'Spline'})))
</script>
<template>
  <template v-if="!framing">
  <ChoiceMenu test-id="picture-preset" :label="t('studio.picture')" :model-value="preset" :options="options" @opened="menuOpen=$event" @update:model-value="looks.style">
    <span class="spacer">{{t('studio.picture')}}</span>
  </ChoiceMenu>
  <ChoiceMenu v-if="state?.renderer?.startsWith('gpu')" test-id="tone-mapping" :label="t('studio.tone')" :model-value="tone" :options="mappings" @opened="menuOpen=$event" @update:model-value="looks.changeTone">
    <span class="spacer">{{t('studio.tone')}}</span>
  </ChoiceMenu>
  <button data-testid="compare-picture" @pointerdown="hold" @lostpointercapture="looks.compare(false)"
    @keydown.space.prevent="looks.compare(true)" @keyup.space.prevent="looks.compare(false)" @blur="looks.compare(false)">{{t('cinemaTools.original')}}</button>
  </template>
  <template v-else>
  <template v-if="state && !state.network && state.duration>=5 && !state.sourceRotation">
    <button :disabled="busy" data-testid="detect-bars" @click="looks.detect">{{t(busy?'loading':'studio.detect')}}</button>
    <label class="row"><input type="checkbox" :checked="looks.automatic.value" @change="looks.toggleAuto"/>{{t('cinemaTools.auto')}}</label>
  </template>
  <button data-testid="picture-save" @click="looks.save(false)">{{t(saved?'studio.forget':'studio.save')}}</button>
  <button v-if="profile" @click="looks.save(true)">{{t(seriesSaved?'studio.forgetSeries':'studio.series')}}</button>
  <small v-if="message" role="status">{{message}}</small>
  </template>
</template>
