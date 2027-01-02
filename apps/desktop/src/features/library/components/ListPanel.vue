<script setup lang="ts">
import {computed,onMounted,ref,watch} from 'vue'
import {useI18n} from 'vue-i18n'
import {Bookmark,Check,ChevronLeft,ChevronRight,Clapperboard,Filter,Play,Plus,Shuffle,Trash2,Tv,X} from 'lucide-vue-next'
import Artwork from './Artwork.vue'
import ListFilters from './ListFilters.vue'
import ListCorrections from './ListCorrections.vue'
import {usePicks} from '../composables/usePicks'
import {entryKey,type Entry} from '../model/lists'
import {fileKey} from '../model/movieGroups'
import {episodeMask,hideSpoilers} from '@/shared/media/spoilers'

const {t}=useI18n()
const dialog=ref<HTMLDialogElement>()
const {store,library,tab,rule,rows,manual,list,selectedTab,selection,selecting,chosen,name,confirm,loading,more,tonight,correcting,
  close,choose,play,playAll,click,reorder,create,load,nextPick,bulk,reconcile}=usePicks()
const {sources,active,smart,indexed}=library
const tabs={filter:Filter,tonight:Clapperboard,following:Tv,later:Bookmark}
const target=computed(()=>rows.value[tonight.value])
function mask(row:Entry) {
  if (hideSpoilers.value) {
    return episodeMask(row.item,library.movies.progress.value.get(fileKey(row.id,row.item.key)),row)
  }
}
const dragged=ref(-1)
const canCorrect=computed(()=>smart.value && selection.value.length && selection.value.every(row=>row.id===active.value?.id && indexed.value.some(record=>record.item.key===row.item.key)))
const naming=ref(false)
const editing=ref(false)
watch(tab,()=>{editing.value=false})
const sourceName=(id:string)=>sources.value.find(entry=>entry.id===id)?.name
function clearLater(){
  store.clear=!store.clear
  localStorage.setItem('later.clear',store.clear?'on':'off')
  reconcile()
}
function submit(){
  create(naming.value)
  naming.value=false
}
onMounted(()=>dialog.value?.showModal())
</script>

<template>
  <dialog ref="dialog" class="picks" :aria-label="t('picks.title')" data-testid="picks" @close="close" @click.self="close">
    <article>
      <header class="row"><strong class="spacer">{{t(store.prompt.length?'picks.add':'picks.title')}}</strong>
        <button v-if="!store.prompt.length" :aria-expanded="editing" data-testid="new-list" @click="editing=!editing"><Plus/>{{t('picks.manual')}}</button>
        <button :title="t('close')" data-testid="close-lists" @click="close"><X/></button>
      </header>
      <p v-if="store.error" role="alert">{{t('picks.error')}}</p>
      <div v-if="store.prompt.length" class="destinations">
        <button v-for="dest in store.lists.filter(entry=>!entry.rule)" :key="dest.id" :data-testid="'to-'+dest.id"
          @click="store.add(dest);!store.error && close()">{{dest.name||t('picks.later')}}<small>{{dest.items.length}}</small></button>
      </div>
      <nav v-else class="row">
        <button v-for="(icon,id) in tabs" :key="id" :aria-pressed="tab===id" :data-testid="'picks-'+id" @click="choose(id)">
          <component :is="icon"/>{{t('picks.'+id)}}
        </button>
        <button v-for="dest in store.lists.slice(1)" :key="dest.id" :aria-pressed="tab===dest.id" data-testid="user-list" @click="choose(dest.id)">
          <span v-if="dest.cover" class="thumb"><Artwork :id="dest.cover.id" :item="mask(dest.cover)?.art??dest.cover.item" poster/></span>
          <Filter v-else-if="dest.rule"/>{{dest.name}}
        </button>
      </nav>
      <ListFilters v-if="selectedTab && !store.prompt.length" v-model="rule" :sources="sources"/>
      <form v-if="store.prompt.length || editing" class="row tools" @submit.prevent="submit">
        <input v-model="name" maxlength="48" :placeholder="t('picks.name')" data-testid="list-name"/>
        <button :disabled="!name.trim()" data-testid="create-list" @click="naming=false"><Plus/>{{t('picks.manual')}}</button>
        <button v-if="!store.prompt.length && tab==='filter'" :disabled="!name.trim()" data-testid="save-rule" @click="naming=true">{{t('picks.smart')}}</button>
      </form>
      <div v-if="list && !store.prompt.length" class="row tools">
        <strong class="spacer cut">{{list.name||t('picks.later')}}</strong>
        <button v-if="tab!=='later'" data-testid="delete-list" type="button" :title="t('picks.del')"
          @click="confirm?store.persist(store.lists.filter(entry=>entry.id!==tab)) && choose('filter'):confirm=true"><Trash2/>{{confirm?t('picks.confirm'):''}}</button>
        <label v-if="tab==='later' && !store.prompt.length"><input type="checkbox" :checked="store.clear" @change="clearLater"/> {{t('picks.clear')}}</label>
      </div>
      <template v-if="!store.prompt.length">
        <section v-if="target && tab==='tonight'" class="tonight row">
          <div class="art"><Artwork :item="mask(target)?.art??target.item" :id="target.id" poster/></div>
          <div><h2>{{mask(target)?.name??target.item.name}}</h2><p>{{target.item.feature?.genres?.join(' · ')}} {{target.item.feature?.minutes?t('minutes',{n:target.item.feature.minutes}):''}}</p>
            <div class="row"><button class="primary" @click="play([target])"><Play/>{{t('picks.play')}}</button>
              <button @click="nextPick">{{t('picks.again')}}</button><button @click="store.prompt=[target]"><Plus/>{{t('picks.add')}}</button></div>
          </div>
        </section>
        <template v-else-if="rows.length">
          <div class="row tools">
            <template v-if="!selecting && tab!=='following'">
              <button v-if="list" :disabled="loading" @click="playAll()" data-testid="play-list"><Play/>{{t('picks.play')}}</button>
              <button v-if="list" :disabled="loading" data-testid="shuffle-list" @click="playAll(true)"><Shuffle/>{{t('picks.shuffle')}}</button>
            </template>
            <button :aria-pressed="selecting" data-testid="select-picks" @click="selection=[];correcting=false;selecting=!selecting"><Check/>{{t('picks.pick')}} {{selection.length||''}}</button>
            <template v-if="selection.length">
              <button @click="store.prompt=selection">{{t('picks.add')}}</button>
              <button data-testid="mark-watched" :disabled="loading" @click="bulk('done')">{{t('picks.done')}}</button>
              <button @click="bulk('unpin')">{{t('picks.unpin')}}</button>
              <button v-if="canCorrect" @click="correcting=!correcting">{{t('picks.correct')}}</button>
              <button v-if="list && selection.length===1" @click="store.change(list.id,{cover:selection[0]})">{{t('picks.cover')}}</button>
              <button v-if="manual" data-testid="batch-remove" @click="bulk('remove')">{{t('picks.remove')}}</button>
            </template>
          </div>
          <ListCorrections v-if="correcting && canCorrect" :entries="selection" @saved="selection=[];correcting=false;load()"/>
          <div class="grid">
            <section v-for="(row,index) in rows" :key="entryKey(row)">
              <button class="card" :draggable="!!manual" :aria-pressed="chosen.has(entryKey(row))" data-testid="pick-card"
                @dragstart="dragged=index" @dragover.prevent @drop.prevent="reorder(dragged,index)" @dragend="dragged=-1"
                @contextmenu.prevent="store.prompt=[row]" @click="click(row)">
                <span class="art"><Artwork :item="mask(row)?.art??row.item" :id="row.id" poster/><Check v-if="chosen.has(entryKey(row))"/></span>
                <span class="cut">{{mask(row)?.name??(row.episode && row.series && row.season!=null?row.series+' · S'+row.season+'E'+row.episode:row.item.name)}}</span>
                <small class="cut">{{[sourceName(row.id),row.item.detail].filter(Boolean).join(' · ')}}</small>
                <small v-if="row.remaining">{{t('picks.episodes',{last:row.latest,count:row.remaining})}}</small>
                <small v-if="row.gaps">{{t('picks.missing',{count:row.gaps})}}</small>
              </button>
              <div v-if="manual" class="row">
                <button :disabled="index===0" :title="t('picks.reorder')" @click="reorder(index,index-1)"><ChevronLeft/></button>
                <button :disabled="index===rows.length-1" :title="t('picks.reorder')" @click="reorder(index,index+1)"><ChevronRight/></button>
                <button :title="t('picks.remove')" @click="store.remove(manual,[row])"><X/></button>
              </div>
            </section>
          </div>
          <button v-if="!manual && more" :disabled="loading" @click="load(true)">{{t('picks.more')}}</button>
        </template>
        <p v-else>{{t(loading?'loading':'picks.empty')}}</p>
      </template>
    </article>
  </dialog>
</template>

<style scoped>
.picks {width:min(920px,94vw);max-width:94vw;max-height:86vh;padding:0;border:none;border-radius:16px;background:#1e1e21;color:inherit;overflow:hidden}
.picks::backdrop {background:#0008}
article {padding:0 24px 24px;max-height:86vh;overflow:auto;scrollbar-gutter:stable}
header {position:sticky;top:0;background:#1e1e21;padding:18px 0 12px;z-index:2;font-size:19px}
button {gap:6px;padding:7px 10px;font-size:13px;border-radius:8px;white-space:nowrap}
button:hover,button[aria-pressed=true] {background:#ffffff12;color:var(--accent)}
button svg {width:16px;height:16px}
.tools,nav {flex-wrap:wrap;margin:8px 0;gap:6px}
.tools {font-size:13px}
article :deep(input:not([type=checkbox])),article :deep(select) {font-size:13px;border:none;padding:9px 10px;border-radius:8px;background:#303035;color:inherit;min-width:0}
.grid {display:grid;grid-template-columns:repeat(auto-fill,minmax(130px,1fr));gap:18px 14px;padding-top:12px}
.card {display:grid;text-align:left;width:100%;padding:0;gap:5px;grid-template-columns:minmax(0,1fr)}
.card:hover,.card[aria-pressed=true] {background:none}
.card[aria-pressed=true] .art {outline:2px solid var(--accent)}
.card .art {width:100%}
nav button {max-width:210px;overflow:hidden}
nav {border-bottom:1px solid #ffffff0f;padding-bottom:10px}
.grid section {content-visibility:auto;contain-intrinsic-size:auto 260px}
@media (prefers-reduced-motion:no-preference) {
  .card .art {transition:filter .18s ease,transform .18s ease}
  .card:hover .art {filter:brightness(1.12);transform:translateY(-2px)}
}
.art,.thumb {position:relative;display:block;aspect-ratio:2/3;border-radius:8px;overflow:hidden}
.art svg {position:absolute;right:6px;top:6px;background:var(--accent);color:black;border-radius:50%;width:23px;height:23px;padding:3px}
.thumb {height:28px}
.tonight {gap:24px;padding-top:14px}
.tonight .art {flex:0 0 26%}
p {margin:20px auto;color:var(--muted);text-align:center}
.destinations {display:grid;gap:6px}
.destinations button {justify-content:space-between}
article:has(.destinations) {padding-bottom:18px}
.picks:has(.destinations) {width:440px}
</style>
