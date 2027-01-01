<script setup lang="ts">
import {ref} from 'vue'
import {invoke} from '@tauri-apps/api/core'
import {useI18n} from 'vue-i18n'
import type {Entry} from '../model/lists'
import {useDesktopPart} from '@/desktop/context'
const props=defineProps<{entries:Entry[]}>()
const emit=defineEmits<{saved:[]}>()
const {t}=useI18n()
const {active,indexed,refreshSource}=useDesktopPart('library')
const title=ref('')
const year=ref<number>()
const busy=ref(false)
const error=ref(false)
async function apply(){
  if(!active.value || !title.value.trim() || busy.value){return}
  busy.value=true
  const source=active.value
  try {
    for(const entry of props.entries){
      if(entry.id!==source.id || !indexed.value.some(row=>row.item.key===entry.item.key)){throw Error()}
      await invoke('correct_title',{id:source.id,key:entry.item.key,title:title.value.trim(),year:year.value||null})
    }
    await refreshSource(source)
    emit('saved')
  }catch{error.value=true}finally{busy.value=false}
}
</script>
<template>
  <form class="row" @submit.prevent="apply">
    <input required maxlength="200" v-model="title" :placeholder="t('picks.search')"/>
    <input type="number" min="1880" max="2200" v-model.number="year" :placeholder="t('picks.year')"/>
    <button class="primary" :disabled="busy">{{t('picks.correct')}} ({{entries.length}})</button>
    <small v-if="error">{{t('picks.error')}}</small>
  </form>
</template>
