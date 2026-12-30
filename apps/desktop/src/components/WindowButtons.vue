<script setup lang="ts">
import { getCurrentWindow } from '@tauri-apps/api/window'
import { useI18n } from 'vue-i18n'
import { Minus, Square, X } from 'lucide-vue-next'

const windowApi=getCurrentWindow()
const {t}=useI18n()
</script>

<template>
  <div class="row frame-buttons">
    <button :aria-label="t('minimize')" @click="windowApi.minimize()"><Minus/></button>
    <button :aria-label="t('maximize')" @click="windowApi.toggleMaximize()"><Square/></button>
    <button :aria-label="t('closeWindow')" @click="windowApi.close()"><X/></button>
  </div>
</template>

<style scoped>
.frame-buttons { gap: 0 }
.frame-buttons button { background: transparent; width: 36px; height: 36px; border-radius: 50%; padding: 0 }
.frame-buttons button:hover { background: #ffffff17 }
.frame-buttons button:last-child:hover:not(:disabled) { background: #c83340 }
.frame-buttons svg { width: 14px; height: 14px; stroke-width: 1.6 }
.frame-buttons button:nth-child(2) svg { width: 11px; height: 11px }
</style>
