<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import { ChevronDown, ChevronUp, LocateFixed, Minus, RotateCcw, X } from 'lucide-vue-next'
import { queueKey, queuePageSize } from '../model/playbackTools'
import type { usePlaybackQueue } from '../composables/usePlaybackQueue'

const props=defineProps<{model:ReturnType<typeof usePlaybackQueue>;activeChapter:number}>()
const emit=defineEmits<{close:[];step:[offset:number];chapter:[index:number]}>()
const {t}=useI18n()
const {queue,activeIndex,hasQueue,chapters,queueFilter,queueList,queueCursor,removals,page,chapterRows,
  focusQueue,locateCurrent,navigateChapters,enterQueue,navigateQueue,changeQueue,undoRemoval}=props.model
</script>

<template>
  <aside class="track-panel contents" data-testid="contents-panel">
    <div class="panel-head">
      <strong class="spacer">{{t('contents')}}</strong>
      <button v-if="hasQueue && (queue.length>queuePageSize || queueFilter.trim())" data-testid="queue-current" :aria-label="t('locateCurrent')" :title="t('locateCurrent')" @click="locateCurrent"><LocateFixed/></button>
      <button v-if="removals.length" :ref="model.undoButton" class="queue-undo" data-testid="queue-undo" :title="t('undoRemoval')" @click="undoRemoval"><RotateCcw/>{{t('undoRemoval')}}</button>
      <button :aria-label="t('close')" @click="emit('close')"><X/></button>
    </div>
    <input v-if="hasQueue && queue.length>12 || chapters.length>1" :ref="model.queueSearch" data-testid="queue-filter" type="search" v-model="queueFilter" :aria-label="t('findContents')" :placeholder="t('findContents')" @keydown="enterQueue" @input="queueCursor=0; queueList?.scrollTo(0,0)"/>
    <div v-if="activeIndex>=0 && page.count>queuePageSize" class="row queue-pages">
      <button :disabled="!page.start" :aria-label="t('prevPage')" :title="t('prevPage')" data-testid="queue-page-prev" @click="focusQueue(page.start-queuePageSize)"><ChevronUp/></button>
      <span aria-live="polite">{{page.start+1}}–{{page.start+page.rows.length}} / {{page.count}}</span>
      <button :disabled="page.start+page.rows.length===page.count" :aria-label="t('nextPage')" :title="t('nextPage')" data-testid="queue-page-next" @click="focusQueue(page.start+queuePageSize)"><ChevronDown/></button>
    </div>
    <div ref="queueList" class="track-scroll">
      <small v-if="queueFilter.trim() && (!hasQueue || !page.count) && !chapterRows.length" data-testid="queue-empty">{{t('emptyQueueSearch')}}</small>
      <template v-if="hasQueue">
        <div v-for="{entry,index,position} in page.rows" :key="queueKey(entry)" class="row queue-item">
          <button class="spacer" data-testid="queue-entry" :data-position="position" :aria-pressed="index===activeIndex" :title="model.displayName(entry)" @keydown="navigateQueue($event,position)" @click="index!==activeIndex && emit('step',index-activeIndex)">
            <span class="cut">{{model.displayName(entry)}}</span>
          </button>
          <div v-if="index!==activeIndex" class="row queue-actions">
            <template v-if="!queueFilter.trim()">
              <button :disabled="!index" :aria-label="t('moveUp')" :title="t('moveUp')" data-testid="queue-up" @click="changeQueue(index,-1,position)"><ChevronUp/></button>
              <button :disabled="index===queue.length-1" :aria-label="t('moveDown')" :title="t('moveDown')" data-testid="queue-down" @click="changeQueue(index,1,position)"><ChevronDown/></button>
            </template>
            <button :aria-label="t('unqueue')" :title="t('unqueue')" data-testid="queue-remove" @click="changeQueue(index,0,position)"><Minus/></button>
          </div>
        </div>
      </template>
      <slot v-if="!queueFilter.trim()" name="bookmarks"/>
      <small v-if="chapterRows.length">{{t('chapters')}}</small>
      <button v-for="(chapter,position) in chapterRows" :key="chapter.index" data-chapter data-testid="chapter" :aria-pressed="chapter.index===activeChapter" @keydown="navigateChapters($event,position)" @click="emit('chapter',chapter.index)">
        <time>{{chapter.time}}</time><span class="cut">{{chapter.title}}</span>
      </button>
      <slot v-if="!queueFilter.trim()" name="tools"/>
    </div>
  </aside>
</template>
