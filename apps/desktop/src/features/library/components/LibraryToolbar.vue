<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import { ArrowDownWideNarrow, Check, ChevronLeft, ChevronRight, FolderOpen, LayoutGrid, RefreshCw } from 'lucide-vue-next'
import HomeLayout from './HomeLayout.vue'
import UpdateMenu from '@/features/updates/components/UpdateMenu.vue'
import WindowButtons from '@/components/WindowButtons.vue'
import { sortModes } from '../model/collections'
import { useDesktopPart } from '@/desktop/context'

const {t}=useI18n()
const {
  active,past,future,travel,heading,detail,personal,unavailable,settingsOpen,search,section,isCatalog,
  seasonPage,layout,posterSize,unified,canIndex,smart,switchMode,filmSet,sortMenu,films,orderFilms,
  filmOrder,changeSort,sortMode,scanning,loading,retrying,refreshSource,playing,settingsTab
}=useDesktopPart('toolbar')
</script>

<template>
  <header class="row topbar" data-tauri-drag-region>
    <nav v-if="active && (past.length || future.length)" class="row travel">
      <button v-if="past.length" data-testid="nav-back" :aria-label="t('goBack')" :data-tip="t('goBack')+' · Alt + ←'" @click="travel(-1)"><ChevronLeft/></button>
      <button v-if="future.length" data-testid="nav-forward" :aria-label="t('goForward')" :data-tip="t('goForward')+' · Alt + →'" @click="travel(1)"><ChevronRight/></button>
    </nav>
    <strong class="cut spacer" data-tauri-drag-region>{{active?heading:t('home')}}</strong>
    <div v-if="active && !detail && !personal && !unavailable" class="row tools">
      <HomeLayout v-if="!settingsOpen && !search && (section==='unified' || !section && isCatalog && !seasonPage)" v-model="layout" v-model:posterSize="posterSize" :unified="unified"/>
      <button v-if="canIndex && !unified" data-testid="mode" :aria-label="t(smart?'switchFolders':'switchLibrary')" @click="switchMode(active)">
        <FolderOpen v-if="smart"/><LayoutGrid v-else/>
      </button>
      <details v-if="filmSet && !search" ref="sortMenu" class="sort-menu" @focusout="!($event.currentTarget as HTMLElement).contains($event.relatedTarget as Node) && sortMenu && (sortMenu.open=false)">
        <summary :aria-label="t('filmOrder')" :data-tip="t('filmOrder')" data-testid="film-order"><ArrowDownWideNarrow/></summary>
        <div class="popover film-order">
          <small>{{t('filmOrder')}}</small>
          <TransitionGroup tag="div" class="film-rows" name="film">
            <div v-for="({item,key},index) in films" :key="key" class="row">
              <span class="cut spacer" :title="item.name">{{index+1}}. {{item.name}}</span>
              <button :aria-label="t('moveShelfUp',{name:item.name})" data-testid="film-up" :aria-disabled="!index" @click="orderFilms(index,-1)"><ChevronLeft/></button>
              <button :aria-label="t('moveShelfDown',{name:item.name})" data-testid="film-down" :aria-disabled="index===films.length-1" @click="orderFilms(index,1)"><ChevronRight/></button>
            </div>
          </TransitionGroup>
          <hr/>
          <button data-testid="release-order" @click="orderFilms()">{{t('releaseOrder')}}<Check v-if="!filmOrder"/></button>
        </div>
      </details>
      <details v-else-if="!filmSet && !seasonPage && section!=='genres' && section!=='topRated'" ref="sortMenu" class="sort-menu" @focusout="!($event.currentTarget as HTMLElement).contains($event.relatedTarget as Node) && sortMenu && (sortMenu.open=false)">
        <summary :aria-label="t('sort')" data-testid="sort"><ArrowDownWideNarrow/></summary>
        <div class="popover">
          <button v-for="mode in sortModes" :key="mode" :data-testid="'sort-'+mode" @click="changeSort(mode)">{{t(mode)}}<Check v-if="mode===sortMode"/></button>
        </div>
      </details>
      <button data-testid="refresh-view" :aria-label="t('refresh')" :disabled="scanning || loading || retrying" @click="refreshSource(active)"><RefreshCw :class="{rotating:retrying || scanning}"/></button>
    </div>
    <UpdateMenu :playing="!!playing" :show-settings="settingsOpen && settingsTab==='updates'"/>
    <WindowButtons/>
  </header>
</template>
