<script setup lang="ts">
import PlaybackQueue from './PlaybackQueue.vue'
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import { Bookmark, BookmarkPlus, Camera, Repeat, Timer, SkipForward, X } from 'lucide-vue-next'
import { clock } from '@/shared/media/domain'
import { usePlaybackUi } from '../composables/playbackContext'

const ui=usePlaybackUi('queue')
const {
  queueModel,activeChapter,step,closeContents,jumpChapter,canBookmark,t,shortcuts,updateBookmark,
  bookmarked,bookmarksFull,currentPosition,bookmarkFailed,bookmarks,canSeek,jumpBookmark,autoIntro,ready,
  looping,resumeAt,loopEnd,state,seekClock,loopStart,markLoop,rendition,saveIntro,localIntro,panel,seek,
  clearIntro,sleepOptions,sleepMode,menuOpen,setSleep,capturing,captureFrames,captureNotice,
  adjustmentFailed
}=ui
</script>

<template>
  <PlaybackQueue :model="queueModel" :active-chapter="activeChapter"
    @step="step" @close="closeContents" @chapter="jumpChapter">
    <template #bookmarks>
      <button data-testid="bookmark-add" :disabled="!canBookmark" :title="t('addBookmark')+' · '+shortcuts.addBookmark" @click="updateBookmark()">
        <BookmarkPlus/>{{t(bookmarked?'bookmarked':bookmarksFull?'bookmarksFull':'addBookmark')}}
        <time class="bookmark-time">{{clock(currentPosition)}}</time>
      </button>
      <small v-if="bookmarkFailed" role="alert">{{t('bookmarkFailed')}}</small>
      <div v-if="bookmarks.length" class="bookmark-list">
        <div v-for="time in bookmarks" :key="time" class="row bookmark">
          <button data-testid="bookmark-jump" :disabled="!canSeek" :title="t('jumpBookmark',{time:clock(time)})" @click="jumpBookmark(time)">
            <Bookmark/><time>{{clock(time)}}</time>
          </button>
          <button data-testid="bookmark-remove" :aria-label="t('removeBookmark',{time:clock(time)})" :title="t('removeBookmark',{time:clock(time)})" @click="updateBookmark(time)"><X/></button>
        </div>
      </div>
    </template>
    <template #tools>
      <label class="row playback-switch">
        <span class="spacer">{{t('autoIntro')}}</span>
        <input v-model="autoIntro" type="checkbox" role="switch" data-testid="auto-intro"/>
      </label>
      <div class="row playback-tool">
      <button class="spacer" data-testid="loop-range" :disabled="!ready || looping || !!resumeAt || (loopEnd===undefined && (state?.seeking || seekClock.target!==undefined))" :aria-pressed="loopStart!==undefined" @click="markLoop()">
          <Repeat/>{{t(loopStart===undefined?'markA':loopEnd===undefined?'markB':'clearLoop')}}
          <time v-if="loopStart!==undefined">{{clock(loopStart)}}{{loopEnd===undefined?'':' – '+clock(loopEnd)}}</time>
          <kbd v-else>{{shortcuts['settings.loop']}}</kbd>
        </button>
        <button v-if="loopStart!==undefined && loopEnd===undefined" :aria-label="t('clearLoop')" @click="markLoop(true)"><X/></button>
      </div>
      <button v-if="!rendition && loopStart!==undefined && loopEnd!==undefined && loopEnd-loopStart>=1 && loopEnd<(state?.duration??0)" :ref="ui.saveIntroButton" data-testid="save-intro" :disabled="looping" @click="saveIntro">
        <SkipForward/>{{t('saveIntro')}}
      </button>
      <div v-else-if="localIntro" class="row playback-tool">
        <button class="spacer" data-testid="custom-intro" @click="panel=undefined;seek(localIntro.start)">
          <SkipForward/>{{t('customIntro')}}<time>{{clock(localIntro.start)}} – {{clock(localIntro.end)}}</time>
        </button>
        <button data-testid="clear-intro" :aria-label="t('clearIntro')" @click="clearIntro"><X/></button>
      </div>
      <div class="row playback-tool">
        <Timer/><span class="spacer">{{t('sleepTimer')}}</span>
        <ChoiceMenu test-id="sleep" :options="sleepOptions" :model-value="sleepMode" :label="t('sleepTimer')" @opened="menuOpen=$event" @update:model-value="setSleep"/>
      </div>
      <div class="row playback-tool">
        <button class="spacer" data-testid="capture" :disabled="!ready || capturing" @click="captureFrames(1)"><Camera/>{{t('saveFrame')}}</button>
        <button data-testid="capture-burst" :disabled="!ready || capturing || state?.paused || state?.ended" @click="captureFrames(3)">{{t('burst')}}</button>
      </div>
      <small v-if="captureNotice" role="status" data-testid="capture-result">{{captureNotice}}</small>
      <small v-if="adjustmentFailed" role="status">{{t('adjustError')}}</small>
    </template>
  </PlaybackQueue>
</template>
