<script setup lang="ts">
import { ref } from 'vue'
import { ChevronRight, RotateCcw } from 'lucide-vue-next'
import { usePlaybackUi } from '../composables/playbackContext'

const {t,live}=usePlaybackUi('picture')
const {library,settings,update,defaults}=live
const expanded=ref(false)
function toggle() {
  expanded.value=!expanded.value
  if (expanded.value) {
    void live.load()
  }
}
function select(id:string) {
  const current=settings.value
  if (current) {
    const ids=current.ids.includes(id)?current.ids.filter(item=>item!==id):[...current.ids,id]
    update({...current,ids})
  }
}
</script>

<template>
  <button data-testid="live-picture" :aria-expanded="expanded" @click="toggle">
    <span class="spacer">{{t('pictureProcessing')}}</span><ChevronRight :style="{rotate:expanded?'90deg':'0deg'}"/>
  </button>
  <div v-if="expanded && settings" class="live-picture">
    <label class="row playback-switch"><span class="spacer">{{t('compareOriginal')}}</span>
      <input type="checkbox" role="switch" data-testid="picture-bypass" :checked="settings.bypass" @change="update({...settings,bypass:!settings.bypass})"/>
    </label>
    <label class="row">{{t('sharpness')}}<input type="range" min="0" max="100" class="spacer" data-testid="live-sharpen"
      :disabled="settings.bypass" :value="settings.sharpen" @input="update({...settings,sharpen:($event.target as HTMLInputElement).valueAsNumber},true)"/>
      <output>{{settings.sharpen}}%</output>
    </label>
    <label v-for="shader in library" :key="shader.id" class="row playback-switch">
      <span class="spacer cut" :title="shader.name">{{shader.name}}</span>
      <input type="checkbox" role="switch" :disabled="settings.bypass" :checked="settings.ids.includes(shader.id)" @change="select(shader.id)"/>
    </label>
    <button data-testid="picture-defaults" @click="defaults"><RotateCcw/>{{t('useDefaults')}}</button>
  </div>
</template>

<style scoped>
.live-picture label { padding: 8px 10px; font-size: 13px; gap: 8px }
.live-picture input[type=range] { width: 90px; accent-color: var(--accent) }
.live-picture output { font-variant-numeric: tabular-nums; min-width: 38px; text-align: right }
</style>
