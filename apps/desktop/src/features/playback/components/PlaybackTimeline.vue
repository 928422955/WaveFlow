<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { clock } from '@/shared/media/domain'
import { previewSecond, usePreview } from '../composables/usePreview'
import PlaybackMarkers from './PlaybackMarkers.vue'
import type { Chapter } from '../model/segments'
import type { PlaybackTimelineView } from '../composables/usePlaybackSnapshot'

const props=defineProps<{timeline:PlaybackTimelineView;mini:boolean;canSeek:boolean;chapters:Chapter[];bookmarks:number[]}>()
const emit=defineEmits<{
  begin:[event:PointerEvent]
  end:[event:PointerEvent]
  hover:[event:PointerEvent]
  leave:[]
  cancel:[]
  scrub:[position:number]
  seek:[position:number]
}>()
const {t}=useI18n()

const elapsed=computed(()=>Math.min(100,100*props.timeline.position/(props.timeline.duration||1))+'%')
const buffered=computed(()=>Math.min(100,100*(props.timeline.position+props.timeline.cache)/(props.timeline.duration||1))+'%')
const previewTime=computed(()=>{
  const {scrubbing,hovering,duration}=props.timeline
  return scrubbing??(hovering===undefined?undefined:hovering*duration)
})
const previewTarget=computed(()=>props.mini || props.timeline.recovering?undefined:previewSecond(previewTime.value,props.timeline.duration))
const {frame:previewFrame,pending:previewPending}=usePreview(computed(()=>props.timeline.session),previewTarget)
const previewDelta=computed(()=>{
  const {dragStart,scrubbing}=props.timeline
  if (dragStart===undefined || scrubbing===undefined) {
    return ''
  }
  const delta=scrubbing-dragStart
  return (delta<0?'−':'+')+clock(Math.abs(delta))
})
const previewChapter=computed(()=>{
  const position=previewTime.value
  if (position===undefined) {
    return ''
  }
  const next=props.chapters.findIndex(chapter=>chapter.time>position)
  return props.chapters[(next===-1?props.chapters.length:next)-1]?.title??''
})
</script>

<template>
  <div class="row timeline">
    <time v-if="mini">{{clock(timeline.position)}}</time>
    <div class="seek-track">
      <PlaybackMarkers :chapters="chapters" :duration="timeline.duration" :bookmarks="bookmarks"/>
      <span v-if="timeline.dragStart!==undefined" class="drag-origin" :style="{left:100*timeline.dragStart/(timeline.duration||1)+'%'}"></span>
      <output v-if="previewTime!==undefined" :style="{'--position':100*previewTime/(timeline.duration||1)+'%'}">
        <span v-if="!mini && (previewPending || previewFrame)" class="preview-picture" :aria-busy="previewPending">
          <img v-if="previewFrame" data-testid="preview-frame" :src="previewFrame" alt=""/>
        </span>
        <span class="preview-caption">
          <span v-if="previewChapter" class="cut">{{previewChapter}}</span>
          <strong>{{clock(previewTime)}}</strong>
          <span v-if="previewDelta" class="delta" data-testid="drag-delta">{{previewDelta}}</span>
        </span>
      </output>
      <input type="range" :style="{'--filled':elapsed,'--buffered':buffered}" data-testid="seek" :aria-label="t('seek')" :aria-valuetext="clock(timeline.position)" min="0" step="0.1" :max="timeline.duration" :value="timeline.position"
        :disabled="!canSeek" @pointerdown.prevent="emit('begin',$event)" @pointerup="emit('end',$event)" @pointermove="emit('hover',$event)" @pointerleave="emit('leave')"
        @pointercancel="emit('cancel')" @lostpointercapture="emit('cancel')" @input="emit('scrub',($event.target as HTMLInputElement).valueAsNumber)" @change="emit('seek',($event.target as HTMLInputElement).valueAsNumber)"/>
    </div>
    <time v-if="mini">−{{clock(timeline.duration-timeline.position)}}</time>
  </div>
</template>
