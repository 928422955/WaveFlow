<script setup lang="ts">
import { motion } from 'motion-v'
import { Eye, ListPlus } from 'lucide-vue-next'
import { useLists } from '../stores/listStore'
import { Bookmark, Clapperboard, Info, Layers, Pencil, Play, RotateCcw, Star, Trash2 } from 'lucide-vue-next'
import { isSeries } from '../model/collections'
import { isSeparated, separateMovie } from '../model/movieGroups'
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import Artwork from './Artwork.vue'
import ArtworkEditor from './ArtworkEditor.vue'
import TitleLogo from './TitleLogo.vue'
import VersionComparison from './VersionComparison.vue'
import { offerCopies } from '../model/versionChoice'
import { clock, qualityLabel } from '@/shared/media/domain'
import { useCinema } from '../composables/cinemaContext'
import { computed, toRefs } from 'vue'

const ui=useCinema()
const lists=useLists()
const {
  hero,current,scenic,season,selectionSource,cover,position,duration,emit,primary,t,episode,verb,choose,
  details,isPinned,pin,episodeLabel,countries,genresLabel,ratingLabel,mediaVersion,minutes,libraryName,mask,revealed,
  score,summary,displayedSummary,directors,isFeatured,featurePerson,show,showOptions,showIndex,switchShow,
  specialMismatch,editionFacts,work,copyIndex,copyOptions,selectCopy,sourceNames
}=ui
const {selection,items,smart}=toRefs(ui.props)
const versionOptions=computed(()=>ui.props.selection?.versions?.map((entry,index)=>({
  value:entry.id,label:mask.value?[t('version')+' '+(index+1),qualityLabel(entry)].filter(Boolean).join(' · '):entry.title
}))??[])
const offline=computed(()=>offerCopies(selectionSource.value,work.value?.copies,ui.props.unavailable))
const missing=computed(()=>{
  const item=ui.props.selection
  return !!item?.selectedVersion && !!item.versions?.length && !item.versions.some(entry=>entry.id===item.selectedVersion)
})
</script>

<template>
  <motion.article v-if="hero && current" :key="hero.key" :initial="{opacity:0,y:10}" :animate="{opacity:1,y:0}" class="details" :class="{scenic,episodic:season && !selection}" :data-testid="selection?'movie-detail':'feature'">
    <Artwork v-if="scenic && !(selection && mask)" :item="hero" :id="selectionSource" wide/>
    <div class="details-copy">
      <div class="title-stack">
        <Artwork v-if="!scenic && cover && !(selection && mask)" :item="hero" :id="selectionSource"/>
        <h1 v-if="selection && mask">{{mask.name}}</h1>
        <TitleLogo v-else :id="selectionSource" :item="hero"/>
        <button class="play-pill" :data-testid="selection?'detail-play':'hero-play'" :disabled="missing || offline || (!selection && !items.length)"
          :style="{'--progress':position && duration?100*position/duration+'%':'100%'}"
          @click="selection?emit('playDetail',selection,position?'resume':undefined):primary(hero)">
          <Transition name="pill" mode="out-in">
            <span :key="current.key+(position?':resume':':play')" class="pill-content">
              <Play v-if="!position" fill="currentColor"/>{{position?t('continuePlay'):!selection && !episode && isSeries(hero)?t('firstEpisode'):verb(current)}}
              <time v-if="position">{{clock(position)}}</time>
            </span>
          </Transition>
        </button>
        <div class="row actions">
          <button v-if="position && !missing && !offline" data-testid="detail-restart" :aria-label="t('restart')" @click="emit('playDetail',current,'restart')"><RotateCcw/></button>
          <button v-if="!selection && !season && isSeries(hero)" data-testid="episodes" :aria-label="t('episodes')" @click="choose(hero)"><Layers/></button>
          <button v-if="!selection && !current.folder" data-testid="details" :aria-label="t('details')" @click="details(current)"><Info/></button>
          <button v-if="!current.folder" :data-testid="selection?'detail-pin':'pin'" :aria-pressed="isPinned(current)" :aria-label="t(isPinned(current)?'unpin':'pin')" @click="pin(current)"><Bookmark :fill="isPinned(current)?'currentColor':'none'"/></button>
          <button v-if="selection && !current.folder" data-testid="add-to-list" :aria-label="t('picks.add')" :title="t('picks.add')" @click="lists.offer(selection,selectionSource)"><ListPlus/></button>
          <ArtworkEditor v-if="selection?!mask:isSeries(hero)" :key="selectionSource+hero.key" :id="selectionSource" :item="hero"/>
          <button v-if="selection && smart && !selection.saved && !selection.sourceId" data-testid="correct-title" :aria-label="t('correctTitle')" @click="emit('back');emit('correct',selection)"><Pencil/></button>
          <button v-if="selection?.saved && !selection.saved.pinned && !selection.saved.remoteOnly" data-testid="forget-progress" :aria-label="t(selection.saved.finished?'forgetFinished':'clearProgress')" @click="emit('updateShelf',selection.saved,true);emit('back')"><Trash2/></button>
        </div>
      </div>
      <div class="synopsis">
        <h2 v-if="episode && !selection" data-testid="episode-title" :title="episodeLabel">{{episodeLabel}}</h2>
        <div class="facts">
          <div class="row fact-line">
            <span v-if="hero.detail">{{hero.detail}}</span>
            <span v-if="countries">{{countries}}</span>
            <span v-if="genresLabel">{{genresLabel}}</span>
            <span v-if="ratingLabel" class="media-badge">{{ratingLabel}}</span>
            <span v-if="mediaVersion?.info?.range" class="media-badge">{{mediaVersion.info.range}}</span>
          </div>
          <div class="row fact-line">
            <span v-if="minutes">{{t('minutes',{n:minutes})}}</span>
            <span v-if="libraryName" class="row fact-library"><Clapperboard/>{{libraryName}}</span>
            <span v-if="score" class="row fact-score" :aria-label="t('rating')"><Star fill="currentColor"/>{{score.toFixed(1)}}</span>
          </div>
        </div>
        <button v-if="mask" class="reveal-episode" data-testid="reveal-episode" @click="revealed=true"><Eye/>{{t('revealEpisode')}}</button>
        <p v-else-if="selection || summary || season" :data-testid="selection?'synopsis':'episode-story'">{{displayedSummary}}</p>
        <div v-if="directors.length || (season && !selection)" class="row credits">
          <span v-if="directors.length" class="directors"><small>{{t('director')}}</small>
            <template v-for="person in directors" :key="person.id??person.name">
              <button v-if="person.id" data-testid="director-films" :aria-pressed="isFeatured(person)" :data-tip="t('personFilms',{name:person.name})" @click="featurePerson(person)">{{person.name}}</button>
              <span v-else>{{person.name}}</span>
            </template>
          </span>
        </div>
        <div v-if="!selection && season && show && showOptions.length>1" class="row edition">
          <ChoiceMenu test-id="show-copy" :label="t('chooseCopy')" :model-value="String(showIndex)" :options="showOptions" @update:model-value="switchShow"/>
          <button class="copy-layout" data-testid="show-layout" @click="separateMovie(show,!isSeparated(show))">{{t(isSeparated(show)?'mergeFilm':'splitFilm')}}</button>
        </div>
        <small v-if="specialMismatch && !selection" data-testid="special-mismatch" role="status">{{t('specialMismatch')}}</small>
        <div v-if="selection" class="row edition">
          <small v-if="offline || missing" role="status">{{t(offline?'offline':'cinemaTools.unavailableVersion')}}</small>
          <VersionComparison v-if="!mask && ((selection.versions?.length??0)>1 || (work?.copies.length??0)>1)" :key="selectionSource+selection.key"/>
          <ChoiceMenu v-if="selection.versions && (missing || selection.versions.length>1)" test-id="detail-version" :label="t('version')" :model-value="missing?undefined:selection.selectedVersion" :options="versionOptions" @update:model-value="emit('version',$event)"/>
          <span v-else-if="versionOptions.length && !mask" class="cut">{{versionOptions[0].label}}</span>
          <span v-if="editionFacts" data-testid="edition-facts">{{editionFacts}}</span>
          <template v-if="work && work.copies.length>1">
            <ChoiceMenu test-id="detail-copy" :label="t('chooseCopy')" :model-value="String(copyIndex)" :options="copyOptions" @update:model-value="selectCopy"/>
            <button class="copy-layout" data-testid="copy-layout" @click="separateMovie(work,!isSeparated(work))">{{t(isSeparated(work)?'mergeFilm':'splitFilm')}}</button>
          </template>
          <span v-else>{{sourceNames.get(selectionSource)}}</span>
        </div>
      </div>
    </div>
  </motion.article>
</template>
