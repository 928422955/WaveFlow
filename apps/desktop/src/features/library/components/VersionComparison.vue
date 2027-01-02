<script setup lang="ts">
import {computed,ref,shallowRef,onBeforeUnmount} from 'vue'
import {invoke} from '@tauri-apps/api/core'
import {useI18n} from 'vue-i18n'
import {Columns2,X} from 'lucide-vue-next'
import type {Card,Details,Version} from '@/shared/media/domain'
import {byteSize,streamRate} from '@/shared/media/playbackStats'
import {useCinema} from '../composables/cinemaContext'
import {fileKey} from '../model/movieGroups'
import {preferenceScopes,readPreference} from '@/shared/media/preferences'
import {recommendVersion} from '../model/versionChoice'

const {selectionSource,sourceNames,work,props,emit}=useCinema()
const {t,locale}=useI18n()
const dialog=ref<HTMLDialogElement>()
const fetched=shallowRef(new Map<string,Version[]>())
const pending=new Set<string>()
let revision=0
const copies=computed(()=>work.value?.copies??(props.selection?[{id:selectionSource.value,item:props.selection}]:[]))
const rows=computed(()=>copies.value.flatMap(({id,item})=>{
  const current=id===selectionSource.value && item.key===props.selection?.key
  const versions=current?props.selection?.versions:fetched.value.get(fileKey(id,item.key))
  return (versions?.length?versions:[undefined]).map(version=>({id,item,version,current,active:current && (!version || props.selection?.selectedVersion===version.id)}))
}))
const rates=computed(()=>rows.value.map(row=>row.version?.bitrate||0))
const pixels=computed(()=>rows.value.map(row=>(row.version?.width||0)*(row.version?.height||0)))
const display=ref({width:0,height:0})
const recommendation=computed(()=>recommendVersion(rows.value.map(({id,item,version})=>{
  const scopes=preferenceScopes({...item,id},version?.id)
  return {version,offline:props.unavailable.has(id),
    audio:readPreference(localStorage,scopes,'preferredAudio')??'original',
    subtitle:readPreference(localStorage,scopes,'preferredSub')??(locale.value==='zh-CN'?'zh':locale.value==='zh-TW'?'zh-Hant':'en')}
}),display.value))
function label(values:number[],value:number,low=false){
  if(!value || values.some(entry=>!entry) || Math.min(...values)===Math.max(...values)){return false}
  return low?Math.min(...values)===value:Math.max(...values)===value
}
function close(){
  revision++
  for(const request of pending){void invoke('cancel_detail',{request}).catch(()=>{})}
  pending.clear()
}
onBeforeUnmount(close)
function open(){
  display.value={width:screen.width*devicePixelRatio,height:screen.height*devicePixelRatio}
  dialog.value?.showModal()
  const operation=++revision
  const queue=copies.value.filter(hit=>!props.unavailable.has(hit.id) && hit.item.key.startsWith('video:') &&
    !(hit.id===selectionSource.value && hit.item.key===props.selection?.key))
  async function load(){
    while(operation===revision && queue.length){
      const hit=queue.shift()!
      const request=crypto.randomUUID()
      pending.add(request)
      try {
        const [,versions]=await invoke<Details>('item_details',{id:hit.id,key:hit.item.key,request})
        if(operation===revision){fetched.value=new Map(fetched.value).set(fileKey(hit.id,hit.item.key),versions)}
      }catch{continue}finally{pending.delete(request)}
    }
  }
  void load()
  void load()
}
function choose(row:{id:string;item:Card;current:boolean;version?:Version}){
  dialog.value?.close()
  if(row.current){
    if(row.version){emit('version',row.version.id)}
  }else{
    emit('copy',{...row.item,sourceId:row.id,selectedVersion:row.version?.id})
  }
}
</script>
<template>
  <button class="copy-layout" :title="t('cinemaTools.compare')" :aria-label="t('cinemaTools.compare')" data-testid="compare-versions" @click="open"><Columns2 :size="17"/></button>
  <Teleport to="body">
    <dialog ref="dialog" class="versions" @close="close" @click.self="dialog?.close()" :aria-label="t('cinemaTools.compare')">
      <header class="row"><strong class="spacer">{{t('cinemaTools.compare')}}</strong><button :aria-label="t('close')" @click="dialog?.close()"><X :size="18"/></button></header>
      <section>
        <button v-for="(row,index) in rows" :key="JSON.stringify([row.id,row.item.key,row.version?.id])" data-testid="version-card"
          :aria-pressed="row.active" :disabled="props.unavailable.has(row.id)" @click="choose(row)">
          <small>{{sourceNames.get(row.id)}} {{row.version?.info?.container}}</small>
          <strong>{{row.version?.title||row.item.name}}</strong>
          <template v-if="row.version">
            <span>{{[row.version.width && row.version.height?row.version.width+' × '+row.version.height:'',row.version.codec,row.version.info?.range,row.version.info?.fps?row.version.info.fps+' fps':''].filter(Boolean).join(' · ')||'—'}}</span>
            <span>{{[streamRate(row.version.bitrate??null),row.version.size?byteSize(row.version.size):''].filter(Boolean).join(' · ')||'—'}}</span>
            <small>{{t('cinemaTools.sound')}}</small><span>{{row.version.info?.audio.join(' / ')||'—'}}</span>
            <small>{{t('cinemaTools.subs')}}</small><span>{{row.version.info?.subtitles.join(' / ')||'—'}}</span>
            <em v-if="recommendation?.index===index" data-testid="version-recommendation">{{t('cinemaTools.recommend.'+recommendation.reason)}}</em>
            <em v-else-if="label(pixels,pixels[index])">{{t('cinemaTools.fine')}}</em>
            <em v-else-if="label(rates,rates[index],true)">{{t('cinemaTools.small')}}</em>
          </template>
          <span v-else>{{props.unavailable.has(row.id)?t('offline'):row.item.detail}}</span>
        </button>
      </section>
    </dialog>
  </Teleport>
</template>
<style scoped>
.versions {max-width:92vw;max-height:82vh;padding:0 20px 20px;background:var(--menu);color:inherit;border:0;border-radius:16px}
.versions::backdrop {background:#0008}
header {padding:18px 0}
section {display:flex;gap:12px;max-width:82vw;max-height:62vh;overflow:auto}
section button {flex:0 0 clamp(186px,26vw,280px);display:flex;flex-direction:column;align-items:start;justify-content:start;padding:16px;gap:8px;white-space:normal;overflow-wrap:anywhere;text-align:left;background:#ffffff09;border-radius:12px;font-size:13px}
section button[aria-pressed=true] {box-shadow:inset 0 0 0 1px var(--accent)}
section button:hover {background:#ffffff14}
small {color:var(--muted)}
em {font-style:normal;color:var(--accent)}
</style>
