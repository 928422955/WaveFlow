<script setup lang="ts">
import PlaybackIssue from './PlaybackIssue.vue'
import UpNext from './UpNext.vue'
import PlayerContextMenu from './PlayerContextMenu.vue'
import PlaybackLoading from './PlaybackLoading.vue'
import PlaybackNotice from './PlaybackNotice.vue'
import { RotateCcw, SkipForward } from 'lucide-vue-next'
import type { PlaybackProps } from '../model/session'
import type { Selection } from '@/shared/media/domain'
import PlayerHeader from './PlayerHeader.vue'
import PlayerDock from './PlayerDock.vue'
import QueuePanel from './QueuePanel.vue'
import QuickPanel from './QuickPanel.vue'
import TrackPanel from './TrackPanel.vue'
import { provide } from 'vue'
import { usePlaybackSession } from '../composables/usePlaybackSession'
import { playerContextKey } from '../composables/playbackContext'

const props=defineProps<PlaybackProps>()
const emit=defineEmits<{close:[],change:[item:Selection],storageError:[],renew:[],detach:[enabled:boolean]}>()
const {screen:ui,panels}=usePlaybackSession(props,emit)
provide(playerContextKey,panels)
const {
  mini,systemMedia,matchStatus,state,playbackPaused,full,immersive,pointerWake,idle,wake,contextOpen,ready,
  shortcuts,contextOptions,setContext,toggle,fullscreen,action,leave,contextPanel,selectContext,surfaceDown,
  surfaceClick,wheelVolume,waitingForFrame,headerVisible,failure,needsLogin,retryPlayback,secondsLeft,
  nextEpisode,countdownMs,step,cancelNext,undoIntro,seekClock,panel,seek,t,skip,skipLabels
}=ui
defineExpose({attachPath:ui.attachPath,remember:ui.remember,retryPlayback,stopDetached:ui.stopDetached})
</script>

<template>
  <main class="player" :class="{mini}" data-testid="player" :data-mini="mini" :data-system-media="systemMedia" :data-sub-match="matchStatus" :data-loaded="state?.loaded" :data-paused="playbackPaused" :data-fullscreen="full" :data-immersive="immersive" @pointermove="pointerWake" @pointerdown="pointerWake" @focusout="!idle && wake()">
    <PlayerHeader/>
    <div class="stage">
      <PlayerContextMenu :open="contextOpen" :ready="ready" :paused="!!state?.paused || !!state?.ended" :muted="!!state?.muted"
        :full="full" :shortcuts="shortcuts" has-contents :options="contextOpen?contextOptions:undefined"
        @update:open="setContext" @toggle="toggle" @fullscreen="fullscreen" @mute="action('mute',!state?.muted)"
        @leave="leave" @panel="contextPanel" @select="selectContext">
        <div :ref="ui.viewport" class="viewport" data-testid="surface"
          @pointerdown="surfaceDown($event);ui.framing.begin($event)" @pointermove="ui.framing.move"
          @pointerup="ui.framing.finish" @pointercancel="ui.framing.finish" @lostpointercapture="ui.framing.finish"
          @click="!ui.framing.moved() && surfaceClick($event)"
          @wheel.prevent="$event.ctrlKey?ui.framing.wheel($event):wheelVolume($event)"></div>
      </PlayerContextMenu>
      <PlaybackLoading :pending="waitingForFrame"/>
      <PlaybackNotice :ref="ui.notice" :below-header="headerVisible" :dragging="dragging"
        :origin="failure || !ready?undefined:seekClock.origin" @undo="seek($event)"/>
      <Transition name="controls">
        <PlaybackIssue v-if="failure" :failure="failure" :mini="mini" :needs-login="needsLogin"
          :alternatives="ui.versions.value" @select="ui.start($event)"
          @renew="emit('renew')" @retry="retryPlayback" @leave="leave"/>
      </Transition>
      <Transition name="controls">
        <UpNext v-if="secondsLeft && nextEpisode" :title="ui.displayName(nextEpisode)" :seconds-left="secondsLeft"
          :countdown-ms="countdownMs" @play="step(1)" @cancel="cancelNext"/>
      </Transition>
      <Transition name="controls">
        <button v-if="undoIntro!==undefined && seekClock.target===undefined && !panel && !contextOpen && !mini && !failure && !secondsLeft" key="undo" class="skip-segment" data-testid="undo-intro" @click="seek(undoIntro)">
          <RotateCcw/>{{t('introUndo')}}
        </button>
        <button v-else-if="skip && !mini" :key="skip.kind" class="skip-segment" data-testid="skip-segment" :title="skip.community?'IntroDB':undefined" @click="seek(skip.end)">
          <SkipForward/>{{t(skipLabels[skip.kind])}}
        </button>
      </Transition>
      <Transition name="sheet">
        <QueuePanel v-if="panel==='contents'"/>
      </Transition>
      <Transition name="sheet">
        <QuickPanel v-if="panel==='picture'||panel==='speed'"/>
      </Transition>
      <Transition name="sheet">
        <TrackPanel v-if="panel==='tracks'"/>
      </Transition>
    </div>
    <PlayerDock/>
  </main>
</template>
