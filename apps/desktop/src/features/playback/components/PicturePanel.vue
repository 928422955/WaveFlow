<script setup lang="ts">
import { computed } from 'vue'
import { ArrowLeft, ChevronRight, RotateCcw } from 'lucide-vue-next'
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import QualityPanel from './QualityPanel.vue'
import ColorPanel from './ColorPanel.vue'
import FrameControls from './FrameControls.vue'
import LivePicture from './LivePicture.vue'
import PictureActions from './PictureActions.vue'
import PictureOutput from './PictureOutput.vue'
import { usePlaybackUi } from '../composables/playbackContext'
import { initialFrame } from '../model/framing'
import { styles } from '../model/pictureStyle'

const {
  renditions,rendition,versions,version,state,qualityStatus,chooseQuality,switchVersion,
  menuOpen,aspectOptions,aspect,t,adjust,picturePage,showPicturePage,adjustmentFailed,looks,
  adjustments,colors,resetPicture,live,framing
}=usePlaybackUi('picture')
const {preset}=looks
const options=computed(()=>[...Object.keys(styles),...(preset.value==='custom'?['custom']:[])].map(value=>({value,label:t('studio.'+value)})))
const pages={
  colors:{label:'colorSettings',test:'picture-colors'},
  effects:{label:'pictureProcessing',test:'live-picture'},
  frame:{label:'frameOptions',test:'frame-options'},
  output:{label:'cinemaTools.output',test:'picture-output'}
} as const
const reset=computed(()=>{
  switch (picturePage.value) {
    case 'colors': return adjustments.some(key=>colors.value[key])?{test:'reset-picture',action:resetPicture}:undefined
    case 'effects': return live.settings.value?{test:'picture-defaults',action:live.defaults}:undefined
    case 'frame': return {test:'frame-reset',action:()=>framing.update(initialFrame())}
  }
})
</script>

<template>
  <div v-if="picturePage" class="panel-head">
    <button :data-testid="picturePage==='colors'?'color-back':'picture-back'" :aria-label="t('goBack')" :data-tip="t('goBack')" @click="showPicturePage()"><ArrowLeft/></button>
    <strong class="spacer">{{t(pages[picturePage].label)}}</strong>
    <button v-if="reset" :data-testid="reset.test" :aria-label="t('useDefaults')" :data-tip="t('useDefaults')" @click="reset.action()"><RotateCcw/></button>
  </div>
  <div :key="picturePage??'main'" class="panel-scroll picture-options">
    <ColorPanel v-if="picturePage==='colors'"/>
    <LivePicture v-else-if="picturePage==='effects'"/>
    <FrameControls v-else-if="picturePage==='frame'"/>
    <PictureOutput v-else-if="picturePage==='output'"/>
    <template v-else>
      <QualityPanel :renditions="renditions" :rendition="rendition"
        :versions="versions" :version="version" :state="state" :quality-status="qualityStatus"
        @choose="chooseQuality" @version="switchVersion" @opened="menuOpen=$event"/>
      <ChoiceMenu test-id="aspect" :options="aspectOptions" :model-value="aspect" :label="t('aspect')" @opened="menuOpen=$event" @update:model-value="adjust('aspect',$event)">
        <span class="spacer">{{t('aspect')}}</span>
      </ChoiceMenu>
      <ChoiceMenu test-id="picture-preset" :label="t('studio.picture')" :model-value="preset" :options="options" @opened="menuOpen=$event" @update:model-value="looks.style">
        <span class="spacer">{{t('studio.picture')}}</span>
      </ChoiceMenu>
      <div class="picture-pages">
        <button v-for="(page,key) in pages" :key="key" :data-testid="page.test" :data-picture-page="key" @click="showPicturePage(key)">
          <span class="spacer">{{t(page.label)}}</span><ChevronRight/>
        </button>
      </div>
    </template>
    <small v-if="adjustmentFailed" role="status">{{t('adjustError')}}</small>
  </div>
  <PictureActions/>
</template>

<style scoped>
.picture-pages { margin-top: 5px; padding-top: 5px; border-top: 1px solid var(--line) }
.picture-options :deep(button),.picture-options :deep(.direct-quality) { width: 100%; min-height: 34px; padding: 6px 10px; gap: 8px; border-radius: 9px; font-weight: 400; text-align: left }
.picture-options :deep(.choice-trigger .cut) { color: #fffb; max-width: 56% }
.picture-options :deep(svg) { width: 14px; height: 14px; color: #fff9 }
.picture-options :deep(.playback-switch) { min-height: 40px; padding: 0 10px; font-size: 13px }
.picture-options :deep(.picture-sliders) { padding: 6px 10px 0; gap: 7px }
@media (prefers-reduced-motion:no-preference) {
  .picture-options { animation: step-in .15s var(--ease) }
}
</style>
