<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import { ArrowLeft, X } from 'lucide-vue-next'
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import type { Preference, Scope } from '../model/preferences'

interface PreferenceRow {
  field:Preference
  label:string
  test:string
  value:string
  choices:{value:string;label:string}[]
}

const {t}=useI18n()
const scope=defineModel<Scope>('scope',{required:true})
defineProps<{options:{value:Scope;label:string}[];rows:PreferenceRow[]}>()
const emit=defineEmits<{back:[];close:[];configure:[field:Preference,value:string]}>()
</script>

<template>
  <div class="track-root">
    <div class="panel-head">
      <button data-testid="defaults-back" :aria-label="t('goBack')" @click="emit('back')"><ArrowLeft/></button>
      <strong class="spacer">{{t('playbackDefaults')}}</strong>
      <button :aria-label="t('close')" @click="emit('close')"><X/></button>
    </div>
    <div class="style-pane panel-scroll">
      <div v-if="options.length>1" class="row">
        <small class="spacer">{{t('preferenceScope')}}</small>
        <ChoiceMenu :model-value="scope" test-id="preference-scope" :options="options"
          :label="t('playbackDefaults')" @update:model-value="scope=$event as Scope"/>
      </div>
      <div v-for="row in rows" :key="row.field" class="row">
        <small class="spacer">{{row.label}}</small>
        <ChoiceMenu :model-value="row.value" :test-id="row.test" :options="row.choices"
          :label="row.label" @update:model-value="emit('configure',row.field,$event)"/>
      </div>
    </div>
  </div>
</template>
