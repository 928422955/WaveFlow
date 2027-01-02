<script setup lang="ts">
import { onBeforeUnmount,onMounted,ref } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import { useI18n } from 'vue-i18n'
import { AudioLines, X } from 'lucide-vue-next'

const props=defineProps<{generation:number;track:number;language:string;delay:number}>()
type Drift={first:number;last:number;duration:number}
const emit=defineEmits<{apply:[value:number];drift:[value:Drift]}>()
const {t}=useI18n()
const available=ref(false)
const busy=ref(false)
const result=ref<number|Drift>()
const feedback=ref('')
let active=true

onMounted(async()=>{
  try {
    const supported=await invoke<boolean>('alignment_available',{generation:props.generation,track:props.track})
    if (active) {
      available.value=supported
    }
  } catch {
    available.value=false
  }
})
onBeforeUnmount(()=>{active=false})

async function analyze() {
  if (busy.value) {
    return
  }
  busy.value=true
  feedback.value=''
  try {
    const offset=await invoke<number|Drift|null>('subtitle_alignment',{
      generation:props.generation,track:props.track,language:props.language
    })
    if (!active) {
      return
    }
    if (offset===null) {
      feedback.value='alignmentUnknown'
    } else if (typeof offset==='number' && Math.abs(offset-props.delay)<0.1) {
      feedback.value='alignmentMatches'
    } else {
      result.value=offset
    }
  } catch {
    feedback.value='alignmentUnknown'
  } finally {
    busy.value=false
  }
}

function signed(seconds:number) {
  return (seconds>0?'+':'')+seconds.toFixed(1)
}

function apply() {
  if (result.value!==undefined && active) {
    if (typeof result.value==='number') {
      emit('apply',result.value)
    } else {
      emit('drift',result.value)
    }
    result.value=undefined
  }
}
</script>

<template>
  <div v-if="available" class="dialogue-alignment" aria-live="polite">
    <template v-if="result!==undefined">
      <button v-if="typeof result==='number'" class="accent spacer" data-testid="confirm-offset" @click="apply">
        {{t('applyOffset',{offset:signed(result)})}}
      </button>
      <button v-else class="accent spacer" data-testid="confirm-drift" @click="apply">
        {{t('applyDrift',{first:signed(result.first),last:signed(result.last)})}}
      </button>
      <button :aria-label="t('close')" :title="t('close')" @click="result=undefined"><X/></button>
    </template>
    <template v-else>
      <button data-testid="auto-align" :disabled="busy" @click="analyze">
        <AudioLines/>{{t(busy?'analyzingDialogue':'alignDialogue')}}
      </button>
      <small v-if="feedback">{{t(feedback)}}</small>
    </template>
  </div>
</template>

<style scoped>
.dialogue-alignment { display:flex; align-items:center; gap:6px; justify-content:center }
.dialogue-alignment button { font-size:13px; padding:6px 10px }
.dialogue-alignment small { font-size:12px; color:var(--muted) }
</style>
