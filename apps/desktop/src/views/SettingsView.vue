<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import { Plus } from 'lucide-vue-next'
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import HomeLayout from '@/features/library/components/HomeLayout.vue'
import SettingsPage from '@/features/settings/components/SettingsPage.vue'
import SourcePreferences from '@/features/sources/components/SourcePreferences.vue'
import { useDesktopPart } from '@/desktop/context'

const {t,locale}=useI18n()
const {
  settingsTab,toggleSettings,posterSize,posterSizes,layout,unified,saved,erase,failure,showEditor
}=useDesktopPart('settings')

const locales=[{value:'zh-CN',label:'简体中文'},{value:'zh-TW',label:'繁體中文'},{value:'en',label:'English'}]
</script>

<template>
  <SettingsPage v-model="settingsTab" @close="toggleSettings(false)">
    <template #general>
      <div class="pref">{{t('language')}}<ChoiceMenu v-model="locale" test-id="locale" :label="t('language')" :options="locales"/></div>
      <div class="pref">{{t('posterSize')}}<ChoiceMenu :model-value="posterSize" test-id="settings-poster" :label="t('posterSize')" :options="posterSizes.map(value=>({value,label:t('posterSizes.'+value)}))" @update:model-value="posterSize=posterSizes.find(size=>size===$event)??'regular'"/></div>
      <div class="pref">{{t('settings.layout')}}<HomeLayout v-model="layout" :unified="unified" settings/></div>
      <small>{{t('settings.history')}}</small>
      <div class="pref"><span>{{t('clearHistory')}}<small>{{t('clearHistoryScope')}}</small></span><button class="danger" data-testid="clear-history" :disabled="!saved.some(title=>!title.pinned)" @click="erase?.showModal()">{{t('settings.clear')}}</button></div>
      <small v-if="failure==='error.storage'" class="error" role="alert">{{t(failure)}}</small>
    </template>
    <template #source-action>
      <button class="add-source" data-testid="settings-add" @click="showEditor()"><Plus/>{{t('add')}}</button>
    </template>
    <template #sources>
      <SourcePreferences/>
    </template>
  </SettingsPage>
</template>
