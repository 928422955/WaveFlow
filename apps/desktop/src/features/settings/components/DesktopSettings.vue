<script setup lang="ts">
import { inject, onBeforeUnmount, onMounted, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { invoke } from '@tauri-apps/api/core'
import { trayKey } from '../composables/useDesktopTray'

const props=defineProps<{version:string}>()
const {t}=useI18n()
const {enabled,failed,pending,change}=inject(trayKey)!
const defaults=ref<[number,number]>()
const error=ref(false)
const copied=ref(false)
let timer:number|undefined

async function refresh() {
  defaults.value=await invoke<[number,number]>('desktop_defaults').catch(()=>undefined)
}

async function perform(target:'defaults'|'config'|'logs'|'copy') {
  error.value=false
  try {
    if (target==='copy') {
      await navigator.clipboard.writeText('WaveFlow '+props.version+' · Windows')
      copied.value=true
      window.clearTimeout(timer)
      timer=window.setTimeout(()=>{copied.value=false},1800)
    } else {
      await invoke('desktop_location',{target})
    }
  } catch {
    error.value=true
  }
}

onMounted(()=>{
  void refresh()
  window.addEventListener('focus',refresh)
})
onBeforeUnmount(()=>{
  window.clearTimeout(timer)
  window.removeEventListener('focus',refresh)
})
</script>

<template>
  <small>Windows</small>
  <label class="pref auth-choice">
    <span>{{t('trayClose')}}<small v-if="failed" role="alert">{{t('trayFailure')}}</small></span>
    <input type="checkbox" role="switch" data-testid="desktop-tray" :checked="enabled" :disabled="pending" @change="change(!enabled)"/>
  </label>
  <div class="pref">
    <span>{{t('defaultPlayer')}}<small v-if="defaults">{{t('defaultFormats',{count:defaults[0],total:defaults[1]})}}</small></span>
    <button data-testid="desktop-defaults" @click="perform('defaults')">{{t('defaultApps')}}</button>
  </div>
  <div class="pref">
    <div class="row">
      <button @click="perform('config')">{{t('configFolder')}}</button>
      <button @click="perform('logs')">{{t('logFolder')}}</button>
    </div>
    <button :disabled="!version" @click="perform('copy')">{{t(copied?'versionCopied':'copyVersion')}}</button>
  </div>
  <small v-if="error" role="alert">{{t('desktopFailure')}}</small>
</template>
