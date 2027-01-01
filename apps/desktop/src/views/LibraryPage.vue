<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import { useRoute } from 'vue-router'
import { FolderOpen, RefreshCw, Server } from 'lucide-vue-next'
import { defineAsyncComponent } from 'vue'
import { useLists } from '@/features/library/stores/listStore'
import { isMediaServer } from '@/shared/media/domain'
import LibrarySidebar from '@/features/library/components/LibrarySidebar.vue'
import LibraryToolbar from '@/features/library/components/LibraryToolbar.vue'
import LibraryEmpty from '@/features/library/components/LibraryEmpty.vue'
import Cinema from '@/features/library/components/Cinema.vue'
import LibrarySearch from '@/features/library/components/LibrarySearch.vue'
import { useDesktopPart } from '@/desktop/context'

const {t}=useI18n()
const lists=useLists()
const ListPanel=defineAsyncComponent(()=>import('@/features/library/components/ListPanel.vue'))
const OfflineSignal=defineAsyncComponent(()=>import('@/components/OfflineSignal.vue'))
const route=useRoute()
const library=useDesktopPart('library')
const {
  settingsOpen,menu,dragging,playing,starting,loading,failure,editor,active,needsLogin,showEditor,
  refreshSource,scanning,davProgress,cancelDav,scraping,scrapeProgress,pickFile,sources,unavailable,
  disconnected,retrying,personal,unified,movieLoading,movies,movieCards,filtered,rootTrail,
  trail,seasons,smart,search,singleLibrary,filmCards,updates,layout,showDetail,openShow,section,
  posterSize,detail,detailLoading,openSection,travel,playDetail,choose,playFirst,navigate,openSaved,
  updateShelf,editTitle,indexed,davScan,shelf,pickHit
}=library
</script>

<template>
  <main :inert="settingsOpen" class="library" @keydown.esc="menu?.open && (menu.open=false,$event.stopPropagation())">
    <div v-if="dragging && !playing" class="drop-hint" data-testid="drop-hint"><FolderOpen/>{{t('dropVideo')}}</div>
    <LibrarySidebar/>
    <ListPanel v-if="lists.open"/>
    <div class="browser" :aria-busy="starting || loading">
      <LibraryToolbar/>
      <div v-if="failure && !editor?.open" class="error row" role="alert">{{t(failure)}}
        <button v-if="active && isMediaServer(active.kind) && ['error.auth','error.credentials'].includes(failure)" data-testid="reconnect-alert" @click="showEditor(active)">{{t('reconnect')}}</button>
        <button v-else-if="active" @click="refreshSource(active)">{{t('retry')}}</button>
      </div>
      <div v-if="scanning && active?.kind==='dav'" class="hint row">
        <small role="status" data-testid="dav-progress">{{t('davProgress',{folders:davProgress[0],videos:davProgress[1]})}}</small>
        <button data-testid="cancel-scan" @click="cancelDav">{{t('cancel')}}</button>
      </div>
      <small v-else-if="scanning" class="hint" role="status">{{t('scanning')}}</small>
      <small v-else-if="scraping" class="hint" role="status">{{t('scraping')}} {{scrapeProgress}}</small>
      <LibraryEmpty v-if="!starting && !active" @add="showEditor()" @open="pickFile"/>
      <template v-else-if="active">
        <section v-if="unavailable && !loading" class="offline-page" role="status" data-testid="offline-page">
          <Server v-if="needsLogin"/><OfflineSignal v-else/>
          <h2>{{t(needsLogin?'sourceExpired':'sourceUnavailable',{source:active.name})}}</h2>
          <p>{{t(needsLogin?'loginHelp':'offlineHelp')}}</p>
          <div class="row">
            <button v-if="needsLogin" class="primary" data-testid="reconnect-alert" @click="showEditor(active)">{{t('reconnect')}}</button>
            <button v-else class="primary" data-testid="retry-source" :disabled="retrying || scanning" @click="refreshSource(active)"><RefreshCw :class="{rotating:retrying}"/>{{t(retrying?'connecting':'retry')}}</button>
            <button v-if="sources.length>1" class="glass" @click="menu && (menu.open=true)">{{t('switchSource')}}</button>
            <button v-else class="glass" @click="pickFile"><FolderOpen/>{{t('open')}}</button>
          </div>
        </section>
        <div v-else-if="loading && !personal || unified && movieLoading && !movies.works.value.length" class="empty" role="status">{{t('loading')}}</div>
        <Cinema v-else :ref="library.cinema" :source="active" :sources="sources" :saved="movies.shelf.value" :items="unified?movieCards:filtered" :trail="unified?rootTrail:trail" :seasons="seasons" :smart="!unified && smart" :search="search" :playing="!!playing" :single-library="singleLibrary && isMediaServer(active.kind)"
          :film-cards="filmCards" :updates="updates" :layout="layout" :works="movies.byFile.value" :progress-map="movies.progress.value" :unavailable="movies.unavailable.value" @copy="showDetail($event,true)" @show="openShow"
          :expanded="section" :poster-size="posterSize" :selection="route.name==='library'?undefined:detail" :detail-loading="detailLoading" @expand="openSection" @details="showDetail" @back="travel(-1)" @play-detail="playDetail" @version="detail && (detail.selectedVersion=$event)"
          @choose="choose" @start-series="playFirst" @navigate="navigate(active,$event)" @open-saved="openSaved" @update-shelf="updateShelf" @correct="editTitle"/>
        <div v-if="!loading && !needsLogin && !disconnected && !failure && !scanning && !filtered.length && !section && !detail" class="empty">
          <button v-if="smart && active.kind==='dav' && !indexed.length" data-testid="rescan" @click="davScan?.showModal()">{{t('scanNow')}}</button>
          <span v-else>{{t('noItems')}}</span>
        </div>
      </template>
    </div>
  </main>
  <LibrarySearch :ref="library.finder" :sources="sources" :saved="shelf" @pick="pickHit"/>
</template>
