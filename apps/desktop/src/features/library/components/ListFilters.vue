<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import {computed,ref} from 'vue'
import {SlidersHorizontal,RotateCcw} from 'lucide-vue-next'
import type { Rule } from '../model/lists'
import type { Source } from '@/shared/media/domain'
const rule=defineModel<Rule>({required:true})
defineProps<{sources:Source[]}>()
const {t}=useI18n()
const expanded=ref(false)
const count=computed(()=>Object.entries(rule.value).filter(([field,value])=>!['text','source'].includes(field) && value).length)
const options={resolution:['2160','1080','720'],codec:['HEVC','AVC','AV1','VP9'],status:['new','started','finished']} as const
const numbers={year:[1880,2200],rating:[0,10],minutes:[1,1440]} as const
</script>
<template>
  <div class="quick row">
    <input class="spacer" v-model.trim="rule.text" type="search" data-testid="filter-text" :placeholder="t('picks.search')" maxlength="80"/>
    <select v-model="rule.source" :aria-label="t('picks.all')">
      <option :value="undefined">{{t('picks.all')}}</option><option v-for="source in sources" :key="source.id" :value="source.id">{{source.name}}</option>
    </select>
    <button :aria-expanded="expanded" data-testid="more-filters" :title="t('picks.filter')" @click="expanded=!expanded"><SlidersHorizontal :size="16"/>{{count||''}}</button>
    <button v-if="count || rule.text || rule.source" :title="t('useDefaults')" data-testid="reset-filters" @click="rule={}"><RotateCcw :size="16"/></button>
  </div>
  <div v-if="expanded" class="list-filters">
    <input v-for="field in (['genre','country','person'] as const)" :key="field" v-model.trim="rule[field]" :data-testid="'filter-'+field" :placeholder="t('picks.'+(field==='person'?'people':field))" maxlength="80"/>
    <input v-for="(range,key) in numbers" :key="key" type="number" v-model.number="rule[key]" :min="range[0]" :max="range[1]" :placeholder="t('picks.'+key)" :data-testid="'filter-'+key"/>
    <select v-for="(values,key) in options" :key="key" v-model="rule[key]" :aria-label="t('picks.'+(key==='resolution'?'quality':key==='status'?'state':'codec'))">
      <option :value="undefined">{{t('picks.'+(key==='resolution'?'quality':key==='status'?'state':'codec'))}}</option>
      <option v-for="value in values" :key="value" :value="value">{{key==='status'?t('picks.'+value):value+(key==='resolution'?'p':'')}}</option>
    </select>
    <label class="row" :title="t('picks.info')"><input type="checkbox" v-model="rule.hdr"/> HDR</label>
  </div>
</template>
<style scoped>
.quick {gap:8px;margin:12px 0}
.quick select {max-width:35%}
.quick button {padding:8px;gap:4px;border-radius:8px}
.quick button:hover,.quick button[aria-expanded=true] {background:#ffffff12;color:var(--accent)}
.list-filters {display:grid;grid-template-columns:repeat(auto-fit,minmax(126px,1fr));gap:8px;margin:12px 0}
</style>
