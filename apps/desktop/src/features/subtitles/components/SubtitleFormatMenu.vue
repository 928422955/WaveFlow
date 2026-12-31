<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import ChoiceMenu from '@/components/ChoiceMenu.vue'

const format=defineModel<string>({required:true})
defineProps<{testId:string}>()
const {t}=useI18n()
const options=computed(()=>[
  {value:'all',label:t('allFormats')},
  {value:'srt',label:'SRT'},
  {value:'ass',label:'ASS'}
])
</script>

<template>
  <ChoiceMenu v-model="format" compact :test-id="testId" :options="options" :label="t('subFormat')"/>
</template>
