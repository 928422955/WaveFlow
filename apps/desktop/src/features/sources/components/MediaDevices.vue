<script setup lang="ts">
import {ref} from 'vue'
import {useI18n} from 'vue-i18n'
import {invoke} from '@tauri-apps/api/core'
import {Radar} from 'lucide-vue-next'
const emit=defineEmits<{choose:[address:string]}>()
const {t}=useI18n()
const pending=ref(false)
const failed=ref(false)
const devices=ref<[string,string][]>()
async function discover(){
  if(pending.value){return}
  pending.value=true
  failed.value=false
  devices.value=undefined
  try {devices.value=await invoke<[string,string][]>('discover_media_servers')}
  catch {failed.value=true}
  finally {pending.value=false}
}
</script>
<template>
  <div class="devices">
    <button type="button" :disabled="pending" data-testid="find-devices" @click="discover"><Radar :size="16"/>{{t(pending?'loading':'studio.discover')}}</button>
    <small v-if="failed||devices?.length===0" role="status">{{t(failed?'dlnaUnavailable':'studio.none')}}</small>
    <button v-for="[name,address] in devices" :key="address" type="button" :title="address" @click="emit('choose',address)">{{name}}</button>
  </div>
</template>
<style scoped>
.devices {display:grid;gap:6px;max-height:140px;overflow:auto}
.devices button {gap:6px;padding:8px;color:var(--accent);border-radius:8px}
.devices button:hover {background:#ffffff0d}
</style>
