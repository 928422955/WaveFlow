<script setup lang="ts">
import { onBeforeUnmount } from 'vue'
import { Bookmark, Columns2, Layers } from 'lucide-vue-next'
import { usePlaybackUi } from '../composables/playbackContext'

const {looks,t}=usePlaybackUi('picture')
const {saved,seriesSaved,profile,message}=looks
function hold(event:PointerEvent) {
  if (event.button===0) {
    const button=event.currentTarget as HTMLButtonElement
    button.setPointerCapture(event.pointerId)
    looks.compare(true)
  }
}
onBeforeUnmount(()=>looks.compare(false))
</script>

<template>
  <div class="picture-actions row" data-testid="picture-actions">
    <button class="compare" data-testid="compare-picture" :data-tip="t('cinemaTools.original')" :aria-label="t('cinemaTools.original')"
      @pointerdown="hold" @lostpointercapture="looks.compare(false)" @pointercancel="looks.compare(false)"
      @keydown.space.prevent="looks.compare(true)" @keyup.space.prevent="looks.compare(false)"
      @keydown.enter.prevent="looks.compare(true)" @keyup.enter.prevent="looks.compare(false)" @blur="looks.compare(false)">
      <Columns2/>{{t('cinemaTools.hold')}}
    </button>
    <small v-if="message" class="cut" role="status">{{message}}</small>
    <button data-testid="picture-save" :aria-pressed="saved" :aria-label="t(saved?'studio.forget':'studio.save')" :data-tip="t(saved?'studio.forget':'studio.save')" @click="looks.save(false)"><Bookmark/></button>
    <button v-if="profile" :aria-pressed="seriesSaved" :aria-label="t(seriesSaved?'studio.forgetSeries':'studio.series')" :data-tip="t(seriesSaved?'studio.forgetSeries':'studio.series')" @click="looks.save(true)"><Layers/></button>
  </div>
</template>

<style scoped>
.picture-actions { flex: none; border-top: 1px solid var(--line); padding-top: 5px; gap: 4px }
.picture-actions button { padding: 7px 9px; border-radius: 8px; color: #fffc; font-size: 13px; gap: 7px }
.picture-actions svg { width: 16px; height: 16px }
.picture-actions .compare { margin-right: auto; white-space: nowrap; touch-action: none }
.picture-actions :is([aria-pressed=true],button:active) { color: var(--accent) }
.picture-actions small { color: var(--muted) }
</style>
