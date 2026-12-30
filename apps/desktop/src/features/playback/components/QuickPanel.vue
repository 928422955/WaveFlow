<script setup lang="ts">
import SpeedPanel from './SpeedPanel.vue'
import ColorPanel from './ColorPanel.vue'
import PicturePanel from './PicturePanel.vue'
import { usePlaybackUi } from '../composables/playbackContext'

const ui=usePlaybackUi('quick')
const {
  panel,menuOffset,t,editingColors
}=ui
</script>

<template>
  <aside :ref="ui.quickMenu" class="track-panel quick-menu"
    :class="panel==='speed'?'speed-panel':'picture-panel'" :style="{'--trigger-offset':menuOffset+'px'}"
    :aria-label="t(panel==='speed'?'speed':'picturePanel')" :data-testid="panel==='speed'?'speed-menu':'picture-panel'">
    <SpeedPanel v-if="panel==='speed'"/>
    <ColorPanel v-else-if="editingColors"/>
    <PicturePanel v-else/>
  </aside>
</template>

<style scoped>
.quick-menu { margin-right: max(var(--edge),var(--trigger-offset)); padding: 6px; border-radius: 16px; transform-origin: bottom center }
.quick-menu :deep(.panel-scroll) { margin-right: -3px; padding-right: 3px }
.speed-panel { width: 124px }

.picture-panel { width: min(280px,calc(100% - 2 * var(--edge))) }
</style>
