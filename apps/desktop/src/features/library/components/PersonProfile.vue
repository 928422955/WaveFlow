<script setup lang="ts">
import {computed,ref,shallowRef,watch} from 'vue'
import {invoke} from '@tauri-apps/api/core'
import type {Credit,Card} from '@/shared/media/domain'
import type {Entry} from '../model/lists'
import {useCinema} from '../composables/cinemaContext'
import Artwork from './Artwork.vue'
const props=defineProps<{person:Credit;source:string;items:Card[]}>()
const {t,openRelated,sourceNames}=useCinema()
type Bio={bio?:string;born?:string;places:string[]}
const profile=shallowRef<Bio>()
const others=shallowRef<Entry[]>([])
const expanded=ref(false)
const portrait=computed<Card>(()=>({name:props.person.name,detail:'',key:'person:'+props.person.id,folder:false,
  feature:{cover:true,backdrop:false,tags:[props.person.tag??'',''],overview:'',genres:[],rating:null,minutes:null}}))
watch([()=>props.person,()=>props.source],([person,id],_,cleanup)=>{
  let active=true
  cleanup(()=>{active=false})
  profile.value=undefined
  others.value=[]
  expanded.value=false
  if(person.id){
    void invoke<Bio>('biography',{id,person:person.id}).then(result=>{
      if(active){profile.value=result}
    }).catch(()=>{})
  }
  if(sourceNames.value.size<2){return}
  void invoke<Entry[]>('library_picks',{filter:{person:person.name,director:person.director,exclude:id},offset:0}).then(result=>{
    if(active){others.value=result}
  }).catch(()=>{})
},{immediate:true})
</script>
<template>
  <article data-testid="person-profile">
    <div class="row heading">
      <span v-if="person.id && person.tag" class="portrait"><Artwork :item="portrait" :id="source"/></span>
      <div>
        <strong>{{person.name}}</strong>
        <small>{{[person.director?t('director'):person.role,profile?.born,...(profile?.places??[])].filter(Boolean).join(' · ')}}</small>
        <p v-if="profile?.bio" :class="{expanded}" @click="expanded=!expanded">{{profile.bio}}</p>
      </div>
    </div>
    <details v-if="others.length" class="others">
      <summary>{{t('cinemaTools.other')}} · {{others.length}}</summary>
      <section>
        <button v-for="entry in others" :key="JSON.stringify([entry.id,entry.item.key])" @click="openRelated({...entry.item,sourceId:entry.id})">
          <span class="poster"><Artwork :item="entry.item" :id="entry.id" poster/></span>
          <span class="cut">{{entry.item.name}}</span><small>{{sourceNames.get(entry.id)}}</small>
        </button>
      </section>
    </details>
    <small v-if="items.length">{{t('picks.works')}} · {{items.length}}</small>
  </article>
</template>
<style scoped>
article {margin:12px var(--gutter);font-size:14px}
.heading {gap:18px;margin-bottom:12px}
.portrait,.poster {position:relative;display:block;overflow:hidden}
.portrait {border-radius:50%;flex:none;width:84px;height:84px}
strong {font-size:20px}
small,p {display:block;color:var(--muted);margin-top:5px}
p {max-width:70ch;line-height:1.55;cursor:pointer}
p:not(.expanded) {display:-webkit-box;-webkit-line-clamp:3;-webkit-box-orient:vertical;overflow:hidden}
summary {cursor:pointer;padding:8px 0}
section {display:flex;gap:14px;overflow-x:auto;padding-bottom:10px}
section button {display:grid;grid-template-columns:124px;gap:4px;text-align:left}
.poster {aspect-ratio:2/3;border-radius:8px}
</style>
