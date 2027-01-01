<script setup lang="ts">
import { computed, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ChevronRight } from 'lucide-vue-next'
import { frequencies, presets } from '@/shared/media/equalizer'

const props=defineProps<{bands:number[],gain:boolean}>()
const emit=defineEmits<{save:[key:'eq'|'replayGain',value:string]}>()
const {t}=useI18n()
const expanded=ref(false)
const curve=computed(()=>Object.entries(presets).find(([,bands])=>bands.every((gain,index)=>gain===props.bands[index]))?.[0]??'custom')

function change(index:number,event:Event) {
  const values=props.bands.slice()
  values[index]=(event.target as HTMLInputElement).valueAsNumber
  emit('save','eq',JSON.stringify(values))
}
</script>

<template>
  <label class="pref auth-choice">
    <span>{{t('trackGain')}}<small>{{t('trackGainHint')}}</small></span>
    <input type="checkbox" role="switch" data-testid="replay-gain" :checked="gain" @change="emit('save','replayGain',String(!gain))"/>
  </label>
  <div class="pref">{{t('equalizer')}}
    <button class="pref-link" data-testid="equalizer" :aria-expanded="expanded" @click="expanded=!expanded">{{t('eq_'+curve)}}<ChevronRight/></button>
  </div>
  <div v-if="expanded" class="equalizer">
    <div class="row">
      <button v-for="(values,key) in presets" :key="key" :data-testid="'equalizer-'+key" :aria-pressed="curve===key" @click="emit('save','eq',JSON.stringify(values))">{{t('eq_'+key)}}</button>
    </div>
    <div class="bands">
      <label v-for="(frequency,index) in frequencies" :key="frequency">
        <output>{{bands[index]>0?'+':''}}{{bands[index]}}</output>
        <input type="range" min="-12" max="12" :value="bands[index]" :aria-label="frequency+' Hz'" :aria-valuetext="bands[index]+' dB'" @input="change(index,$event)"/>
        {{frequency}}
      </label>
    </div>
  </div>
</template>

<style scoped>
.equalizer { padding: 14px; background: #ffffff06; border-radius: 12px }
.equalizer button[aria-pressed=true] { color: var(--accent) }
.bands { display: grid; grid-template-columns: repeat(10,1fr); margin-top: 16px }
.bands label { display: grid; justify-items: center; gap: 8px; color: var(--muted); font-size: 12px; font-variant-numeric: tabular-nums }
.bands input { writing-mode: vertical-lr; direction: rtl; height: 118px; width: 20px; accent-color: var(--accent); appearance: auto }
</style>
