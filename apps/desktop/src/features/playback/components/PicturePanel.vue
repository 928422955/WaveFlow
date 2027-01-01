<script setup lang="ts">
import QualityPanel from './QualityPanel.vue'
import LivePicture from './LivePicture.vue'
import FrameControls from './FrameControls.vue'
import PictureStyles from './PictureStyles.vue'
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import { ChevronRight } from 'lucide-vue-next'
import { usePlaybackUi } from '../composables/playbackContext'

const ui=usePlaybackUi('picture')
const {
  renditions,rendition,automaticQuality,versions,version,state,qualityStatus,chooseQuality,switchVersion,
  menuOpen,aspectOptions,aspect,t,adjust,hdrOptions,sdr,transferOptions,sdrTransfer,showColors,
  adjustmentFailed
}=ui
</script>

<template>
  <div class="panel-scroll picture-options">
    <QualityPanel :renditions="renditions" :rendition="rendition" :automatic-quality="automaticQuality"
      :versions="versions" :version="version" :state="state" :quality-status="qualityStatus"
      @choose="chooseQuality" @version="switchVersion" @opened="menuOpen=$event"/>
    <ChoiceMenu test-id="aspect" :options="aspectOptions" :model-value="aspect" :label="t('aspect')" @opened="menuOpen=$event" @update:model-value="adjust('aspect',$event)">
      <span class="spacer">{{t('aspect')}}</span>
    </ChoiceMenu>
    <ChoiceMenu test-id="hdr" :options="hdrOptions" :model-value="sdr?'sdr':'auto'" :label="t('hdrMode')" @opened="menuOpen=$event" @update:model-value="adjust('sdr',$event==='sdr')">
      <span class="spacer">{{t('hdrMode')}}</span>
    </ChoiceMenu>
    <ChoiceMenu test-id="sdr-transfer" :options="transferOptions" :model-value="sdrTransfer" :label="t('sdrTransfer')" @opened="menuOpen=$event" @update:model-value="adjust('sdrTransfer',$event)">
      <span class="spacer">{{t('sdrTransfer')}}</span>
    </ChoiceMenu>
    <button :ref="ui.colorButton" data-testid="picture-colors" @click="showColors(true)">
      <span class="spacer">{{t('colorSettings')}}</span><ChevronRight/>
    </button>
    <PictureStyles/>
    <LivePicture/>
    <FrameControls/>
    <small v-if="adjustmentFailed" role="status">{{t('adjustError')}}</small>
  </div>
</template>

<style scoped>
.picture-options :deep(button),.picture-options :deep(.direct-quality) { width: 100%; min-height: 39px; padding: 7px 10px; gap: 8px; border-radius: 10px; font-weight: 400; text-align: left }
.picture-options :deep(.spacer) { white-space: nowrap }
.picture-options :deep(.cut) { color: #fffb; max-width: 65% }
.picture-options :deep(svg) { width: 14px; height: 14px; color: #fff9 }
</style>
