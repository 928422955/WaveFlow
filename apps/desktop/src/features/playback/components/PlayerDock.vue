<script setup lang="ts">
import PlaybackTransport from './PlaybackTransport.vue'
import PlaybackTimeline from './PlaybackTimeline.vue'
import { Captions, CaptionsOff, History, Maximize, Minimize, Play, Repeat2, RotateCcw } from 'lucide-vue-next'
import { clock } from '@/shared/media/domain'
import PlaybackVolume from './PlaybackVolume.vue'
import { usePlaybackUi } from '../composables/playbackContext'

const ui=usePlaybackUi('dock')
const props=ui.props
const {
  immersive,secondsLeft,timeline,mini,canSeek,chapters,bookmarks,beginDrag,endDrag,hoverTime,hovering,
  abortDrag,scrubbing,seek,resumeAt,t,resume,queue,activeIndex,showPlay,ready,recoveryTimeline,failure,
  backStep,forwardStep,step,toggle,currentPosition,panel,showPanel,state,autoplay,toggleAutoplay,shortcuts,
  resolution,selectedSub,full,fullscreen
}=ui
</script>

<template>
  <Transition name="controls">
    <footer :ref="ui.controls" v-show="!failure && (!immersive || secondsLeft>0)" :class="{reserved:immersive && secondsLeft>0}">
      <PlaybackTimeline :timeline="timeline" :mini="mini" :can-seek="canSeek" :chapters="chapters" :bookmarks="bookmarks" :names="ui.bookmarkNames.value"
        @begin="beginDrag" @end="endDrag" @hover="hoverTime" @leave="hovering=undefined"
        @cancel="abortDrag" @scrub="scrubbing=$event" @seek="seek($event,undefined,'timeline')"/>
      <div v-if="resumeAt" class="row prompt">
        <History/><span class="spacer">{{t('resume',{time:clock(resumeAt)})}}</span>
        <button class="accent" data-testid="resume" @click="resume(resumeAt)"><Play fill="currentColor"/>{{t('continuePlay')}}</button>
        <button class="restart" @click="resume(0)"><RotateCcw/>{{t('restart')}}</button>
      </div>
      <div class="playback">
        <PlaybackVolume v-if="!mini"/>
        <PlaybackTransport :queue-size="queue.length" :active-index="activeIndex" :show-play="!!showPlay"
          :disabled="!ready && (!recoveryTimeline || !!failure)" :back-step="backStep" :forward-step="forwardStep"
          @step="step" @toggle="toggle" @skip="seek(currentPosition+$event)"/>
        <div v-if="!mini" class="row options">
          <button :ref="ui.speedButton" class="quick-trigger" data-testid="speed" :aria-label="t('speed')" aria-haspopup="listbox" :aria-expanded="panel==='speed'" @click="showPanel('speed')">{{state?.speed??1}}×</button>
          <button v-if="props.item.episode" data-testid="autoplay" :aria-label="t('autoplay')" :aria-pressed="autoplay" @click="toggleAutoplay"><Repeat2/></button>
          <button :ref="ui.pictureButton" class="quick-trigger" data-testid="picture" :disabled="!ready" :aria-expanded="panel==='picture'" :aria-label="t('picturePanel')" :data-key="shortcuts.picturePanel" @click="showPanel('picture')">{{resolution}}</button>
          <button data-testid="tracks" :disabled="!ready" :aria-pressed="panel==='tracks'" :aria-label="t('trackSettings')" :data-key="shortcuts.trackSettings" @click="showPanel('tracks')"><CaptionsOff v-if="selectedSub && !state?.subEnabled"/><Captions v-else/></button>
          <button data-testid="fullscreen" :aria-label="t(full?'exitFull':'fullscreen')" :data-key="shortcuts.fullscreen" @click="fullscreen"><Minimize v-if="full"/><Maximize v-else/></button>
        </div>
      </div>
    </footer>
  </Transition>
</template>

<style scoped>
.player .playback .options .quick-trigger { width: auto; min-width: 42px; padding-inline: 8px; border-radius: 20px; font-size: 14px; font-weight: 600 }
.player .options .quick-trigger[aria-expanded=true] { color: var(--accent); background: #ffffff14 }
</style>
