<script setup lang="ts">
import { motion } from 'motion-v'
import { ArrowLeft, Bookmark, ChevronRight } from 'lucide-vue-next'
import Artwork from './Artwork.vue'
import { useCinema } from '../composables/cinemaContext'
import { toRefs } from 'vue'
import LibraryShelf from './LibraryShelf.vue'

const ui=useCinema()
const {
  expanded,season,t,emit,genres,focusKey,shelves,library,unifiedHome
}=ui
const {trail,singleLibrary,source,search,items}=toRefs(ui.props)
</script>

<template>
  <motion.div :key="expanded" :initial="{opacity:0,y:7}" :animate="{opacity:1,y:0}" class="sections">
    <div v-if="!season && trail.length && !(singleLibrary && trail.length===1)" class="row path">
      <button data-testid="up" :aria-label="t('returnTo')" @click="emit('navigate',trail.slice(0,-1))"><ArrowLeft/></button>
      <button @click="emit('navigate',[])">{{source.name}}</button>
      <template v-for="(entry,index) in trail" :key="entry.key">
        <ChevronRight/><button class="cut" @click="emit('navigate',trail.slice(0,index+1))">{{entry.name}}</button>
      </template>
    </div>
    <div v-if="genres.length" class="genres">
      <button v-for="[name,item] in genres" :key="name" data-testid="genre" class="cover-card" :data-card="'genre:'+name" @focus="focusKey='genre:'+name" @click="emit('expand','genre:'+name)">
        <Artwork v-if="item.feature?.backdrop" :item="item" :id="source.id" wide/>
        <strong>{{name}}</strong>
      </button>
    </div>
    <LibraryShelf v-for="shelf in shelves" :key="shelf.label" :shelf="shelf"/>
    <section v-if="expanded==='favorites' && !search && !shelves.length" class="personal-empty" data-testid="favorites-empty">
      <Bookmark/><h2>{{t('noFavorites')}}</h2><p>{{t('favoriteHint')}}</p>
    </section>
    <p v-else-if="library && !season && items.length && !shelves.length" class="empty">{{t('hiddenShelves')}}</p>
    <p v-else-if="expanded && !shelves.length && !genres.length" class="empty">{{t(unifiedHome?'unifiedEmpty':'noItems')}}</p>
  </motion.div>
</template>
