<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { invoke } from '@tauri-apps/api/core'
import { ArrowDown, ArrowUp, Trash2 } from 'lucide-vue-next'
import { setting } from '../model/settings'

type Shader={name:string;id:string;enabled:boolean}
const {t}=useI18n()
const items=ref<Shader[]>([])
const busy=ref(false)
const failed=ref(false)
const sharpness=setting('sharpen','0')
async function update(action:string,id?:string) {
  busy.value=true
  failed.value=false
  try {
    items.value=await invoke<Shader[]>('shader_library',{action,id})
  } catch {
    failed.value=true
  } finally {
    busy.value=false
  }
}
onMounted(()=>void update('list'))
</script>

<template>
  <label class="pref">{{t('sharpness')}}<span class="row"><input type="range" data-testid="sharpness" min="0" max="100" v-model="sharpness"/><output>{{sharpness}}%</output></span></label>
  <div class="pref">
    <span>{{t('shaders')}}<small>{{t('shaderHelp')}}</small></span>
    <div class="row">
      <button :disabled="busy" @click="update('file')">{{t('shaderFile')}}</button>
      <button :disabled="busy" @click="update('folder')">{{t('settings.browse')}}</button>
    </div>
  </div>
  <small v-if="failed" role="status">{{t('shaderError')}}</small>
  <div v-for="(shader,index) in items" :key="shader.id" class="pref">
    <label class="row cut"><input type="checkbox" :checked="shader.enabled" :disabled="busy" @change="update('toggle',shader.id)"/><span class="cut" :title="shader.name">{{shader.name}}</span></label>
    <div class="row tools">
      <button :disabled="busy || index===0" :aria-label="t('shaderUp')" @click="update('up',shader.id)"><ArrowUp :size="16"/></button>
      <button :disabled="busy || index+1>=items.length" :aria-label="t('shaderDown')" @click="update('down',shader.id)"><ArrowDown :size="16"/></button>
      <button :disabled="busy" :aria-label="t('shaderRemove')" @click="update('remove',shader.id)"><Trash2 :size="16"/></button>
    </div>
  </div>
</template>
<style scoped>
.tools { flex: none }
</style>
