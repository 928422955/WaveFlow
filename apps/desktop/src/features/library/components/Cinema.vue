<script setup lang="ts">
import { computed } from 'vue'
import { RouterView, useRouter, type RouteLocationNormalizedLoaded } from 'vue-router'
import type { CinemaProps, CinemaEvents } from '../model/cinema'
import { provideCinema } from '../composables/cinemaContext'
import LibraryHero from './LibraryHero.vue'
import LibraryHome from './LibraryHome.vue'
import RelatedShelf from './RelatedShelf.vue'

const props=defineProps<CinemaProps>()
const emit=defineEmits<CinemaEvents>()
const ui=provideCinema(props,emit)
const {capture,restoreView,toTop,selectSpecial,episode}=ui
const router=useRouter()
const libraryRoute=computed<RouteLocationNormalizedLoaded>(previous=>{
  const route=router.currentRoute.value
  return route.name==='player' && previous?previous:route
})
defineExpose({capture,restoreView,toTop,selectSpecial,episode})
</script>

<template>
  <section :ref="ui.scroll" class="cinema" :data-poster-size="posterSize" @keydown="ui.move">
    <RouterView v-if="selection" :route="libraryRoute"/>
    <template v-else>
      <LibraryHero/>
      <LibraryHome/>
      <RelatedShelf/>
    </template>
  </section>
</template>
