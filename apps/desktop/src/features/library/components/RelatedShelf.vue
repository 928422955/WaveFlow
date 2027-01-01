<script setup lang="ts">
import CastShelf from './CastShelf.vue'
import PersonProfile from './PersonProfile.vue'
import ShelfNavigation from './ShelfNavigation.vue'
import { fileKey } from '../model/movieGroups'
import MediaInfo from './MediaInfo.vue'
import Artwork from './Artwork.vue'
import { useCinema } from '../composables/cinemaContext'

const ui=useCinema()
const {
  hero,current,credits,selectionSource,overflow,isFeatured,featurePerson,measureRail,mediaVersion,studios,
  premiered,filmography,related,relatedHeading,t,railScroll,visibleCount,sourceId,focusCard,openRelated
}=ui
</script>

<template>
  <template v-if="hero && current">
    <CastShelf v-if="credits.length" :credits="credits" :source="selectionSource" :overflow="overflow.cast"
      :is-featured="isFeatured" @select="featurePerson" @measure="measureRail"/>
    <MediaInfo :version="mediaVersion" :studios="studios" :premiered="premiered"/>
    <section v-if="filmography || related.length" :ref="ui.relatedRow" class="shelf related">
      <div class="row shelf-heading">
        <h2 class="cut">{{relatedHeading}}</h2>
        <button v-if="filmography" class="see-all" data-testid="close-person" @click="filmography=undefined">{{t('close')}}</button>
      </div>
      <PersonProfile v-if="filmography" :person="filmography.person" :source="selectionSource" :items="related"/>
      <div v-if="filmography && !related.length" class="row" role="status" data-testid="person-status">
        <small>{{t(filmography.status==='loading'?'loading':filmography.status==='failed'?'personFailed':'noPersonFilms')}}</small>
        <button v-if="filmography.status==='failed'" class="see-all" data-testid="retry-person" @click="featurePerson(filmography.person)">{{t('retry')}}</button>
      </div>
      <div v-else :key="relatedHeading" class="covers rail poster" data-rail="related" :aria-label="relatedHeading" @scroll.passive="railScroll($event,'related',related.length)">
        <div v-for="item in related.slice(0,visibleCount('related'))" :key="fileKey(sourceId(item),item.key)" class="tile">
          <button class="cover-card" :data-testid="filmography?'person-film':'related-film'" :data-card="'related:'+fileKey(sourceId(item),item.key)" @focus="focusCard($event,item)" @click="openRelated(item)">
            <span class="cover"><Artwork :item="item" :id="sourceId(item)" poster/></span>
            <span class="caption">{{item.name}}</span>
          </button>
        </div>
      </div>
      <ShelfNavigation v-if="related.length" :overflow="overflow.related"/>
    </section>
  </template>
</template>
