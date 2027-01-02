<script setup lang="ts">
import { computed, watch } from 'vue'
import { useLists } from '../stores/listStore'
import { usePosterClip } from '../composables/usePosterClip'
import { ChevronRight, Folder, Info, Play, Star } from 'lucide-vue-next'
import type { Card } from '@/shared/media/domain'
import Artwork from './Artwork.vue'
import { clock } from '@/shared/media/domain'
import { useCinema } from '../composables/cinemaContext'

const ui=useCinema()
const lists=useLists()
const {clip,hover,reset}=usePosterClip()
const {
  season,previewEpisode,cancelPreview,focusCard,details,choose,newEpisode,t,posterFacts,progressByKey,
  cardRecord,sourceId
}=ui
const props=defineProps<{item:Card;shape:string;label:string;current:boolean;folderView?:boolean}>()
const source=computed(()=>sourceId(props.item))
const record=computed(()=>cardRecord(props.item))
const mask=computed(()=>ui.maskFor(props.item))
const title=computed(()=>mask.value?.name??props.item.name)
watch(()=>!!mask.value,reset,{flush:'sync'})
const position=computed(()=>record.value?.position??0)
const finished=computed(()=>record.value?.finished)
function contextMenu(event:MouseEvent) {
  if (props.folderView) {
    return
  }
  event.preventDefault()
  if (!props.item.folder && !props.item.setName) {
    lists.offer(props.item,source.value)
  }
}

const percent=computed(()=>{
  const saved=record.value
  return saved?.duration && !saved.finished?Math.min(100,100*saved.position/saved.duration):0
})
</script>

<template>
  <div class="tile" @contextmenu="contextMenu"
    @pointerenter="!mask && !season && !ui.props.playing && !ui.props.unavailable.has(source) && hover($event,item,ui.props.sources.find(entry=>entry.id===source))" @pointerleave="reset" @pointerdown="reset">
    <button class="cover-card" :data-testid="item.setName?'film-set':item.saved?(item.saved.pinned?'favorite':item.saved.finished?'finished':'continue'):item.folder?'folder':'video'" :title="!mask && !item.setName && shape==='poster' && item.feature?.overview?undefined:title"
      :class="{'current-episode':current}" :aria-current="season && current?'true':undefined"
      @pointerenter="season && $event.pointerType==='mouse' && previewEpisode(item)" @pointerleave="cancelPreview" :data-card="JSON.stringify([label,source,item.key,item.saved?.version])" @focus="focusCard($event,item)"
      @click="shape==='poster' || item.saved?.pinned?details(item):choose(item)">
      <span class="cover">
        <Artwork :key="mask?'series':'original'" :item="mask?.art??item" :id="source" :poster="shape==='poster'" :wide="shape!=='poster' && !!(mask?.art??item).feature?.backdrop"/>
        <img v-if="!mask && clip" :src="clip" class="clip" data-testid="poster-clip" alt=""/>
        <span v-if="!mask && !item.setName && shape==='poster' && item.feature?.overview" class="poster-preview" data-testid="poster-preview">
          <span v-if="item.feature.genres.length" class="cut">{{item.feature.genres.join(' / ')}}</span>
          <span>{{item.feature.overview}}</span>
        </span>
        <span v-if="percent" class="watched" :style="{'--watched':percent+'%'}"></span>
        <span v-if="item.folder && (folderView || !item.feature)" class="folder-symbol"><Folder/></span>
        <span v-if="season && newEpisode(item)" class="episode-badge" data-testid="new-episode">{{t('newEpisode')}}</span>
        <span v-else-if="!item.setName && !finished && !position && (shape==='poster' || season)" class="new-corner" :aria-label="t('unwatched')"></span>
        <span v-if="shape!=='poster' || item.folder && !item.feature?.overview" class="cover-action"><component :is="item.folder?ChevronRight:Play" fill="currentColor"/></span>
      </span>
      <template v-if="shape==='poster'">
        <span class="poster-title">
          <span class="caption">{{title}}</span>
          <span v-if="!item.setName && item.feature?.rating" class="poster-score" :aria-label="t('rating')+' '+item.feature.rating.toFixed(1)"><Star fill="currentColor"/>{{item.feature.rating.toFixed(1)}}</span>
        </span>
        <small class="poster-facts" data-testid="poster-facts">{{posterFacts(item)}}</small>
      </template>
      <span v-else class="caption" @click="season && $event.stopPropagation()"><span v-if="season && !mask" class="episode-no">{{item.detail.replace('#','')}}</span>{{title}}</span>
      <slot v-if="folderView"/>
      <small v-else-if="item.saved?.position">{{t('remaining',{time:clock(item.saved.duration-item.saved.position)})}}</small>
      <small v-else-if="item.detail && !season && shape!=='poster'">{{item.detail}}</small>
      <small v-else-if="season && position">{{t('remaining',{time:clock((progressByKey.get(item.key)?.duration??0)-position)})}}</small>
      <small v-else-if="season && item.feature?.minutes">{{t('minutes',{n:item.feature.minutes})}}</small>
    </button>
    <button v-if="shape==='poster' && !item.folder" class="quick-play" data-testid="quick-play" :aria-label="t('quickPlay')+' · '+title" @click="choose(item)"><Play fill="currentColor"/></button>
    <button v-if="!item.folder" class="tile-info" :aria-label="t('info')" @click="details(item)"><Info/></button>
  </div>
</template>

<style scoped>
.cover .clip {position:absolute;inset:0;width:100%;height:100%;object-fit:cover;animation:show-clip .24s ease-out}
@keyframes show-clip {from {opacity:0}}
</style>
