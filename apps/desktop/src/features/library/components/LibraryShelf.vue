<script setup lang="ts">
import ShelfNavigation from './ShelfNavigation.vue'
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import { useCinema } from '../composables/cinemaContext'
import { toRefs } from 'vue'
import type { Shelf } from '../model/cinema'
import { usePosterWindow } from '../composables/usePosterWindow'
import PosterCard from './PosterCard.vue'
import ServerFolderCard from './ServerFolderCard.vue'

const ui=useCinema()
const {
  season,unifiedHome,expanded,library,t,seasonLabel,selectSeason,unread,showKey,seasonNumber,
  missingEpisodes,expandShelf,measureRail,shortcuts,focusKey,emit,visibleCount,sourceId,episode,
  reveal,overflow
}=ui
const {seasons,search,updates,source}=toRefs(ui.props)
const props=defineProps<{shelf:Shelf}>()
const windowed=usePosterWindow(props)
const {bounded,entries,spacing,onScroll,total}=windowed
</script>

<template>
  <section class="shelf">
    <div v-if="season || unifiedHome || !expanded && !(library && shelf.label==='continueWatching')" class="row shelf-heading">
      <ChoiceMenu v-if="season && shelf.label==='videos'" class="season" test-id="season" :label="t('episodes')" :model-value="season.key" :options="seasons.map(entry=>({value:entry.key,label:seasonLabel(entry)}))" @update:model-value="selectSeason"/>
      <div v-if="season && shelf.label==='videos'" class="row season-count">
        <button v-if="unread.size && !search" class="see-all" data-testid="read-episodes" :title="t('readEpisodes')" :aria-label="t('readEpisodes')" @click="updates.read(source.id,showKey,seasonNumber)">{{t('newEpisodes',{count:unread.size},unread.size)}} · {{t('dismissUpdates')}}</button>
        <small v-if="missingEpisodes" class="cut" data-testid="episode-gaps" :title="missingEpisodes">{{missingEpisodes}}</small>
        <small data-testid="season-count">{{t('episodeCount',{count:shelf.entries.length},shelf.entries.length)}}</small>
      </div>
      <h2 v-if="!season || shelf.label!=='videos'">{{t(shelf.label)}}<small class="sr-only">{{total}}</small></h2>
      <button v-if="library && !season" class="see-all" :data-testid="'expand-'+shelf.label" @click="expandShelf(shelf.label)">{{t('seeAll')}}</button>
    </div>
    <div v-if="shelf.shape==='shortcuts'" class="covers rail shortcuts" data-rail="shortcuts" @scroll.passive="measureRail($event.currentTarget as HTMLElement)">
      <button v-for="link in shortcuts" :key="link.label" class="cover-card" :data-testid="'shortcut-'+link.label" :data-card="'shortcut:'+link.label" @focus="focusKey='shortcut:'+link.label" @click="emit('expand',link.label)">
        <span class="cover"><component :is="link.icon"/></span><span class="caption">{{t(link.label)}}</span>
      </button>
    </div>
    <div v-else :ref="windowed.rail" class="covers" :style="spacing" :data-rail="shelf.label" :aria-label="t(shelf.label.startsWith('genre:')?'genres':shelf.label)" :class="[shelf.shape,{rail:library}]" @scroll.passive="onScroll" @keydown="windowed.onPageKey">
      <component :is="shelf.label==='folders'?ServerFolderCard:PosterCard" v-for="item in entries"
        :key="JSON.stringify([sourceId(item),item.key,item.saved?.version])" :item="item"
        :label="shelf.label" :shape="shelf.shape" :current="episode?.key===item.key"/>
      <button v-if="!bounded && visibleCount(shelf.label)<total" class="load-more" @click="reveal(shelf.label,total)">{{t('more')}}</button>
    </div>
    <ShelfNavigation v-if="library" :overflow="overflow[shelf.label]"/>
  </section>
</template>
