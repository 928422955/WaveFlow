<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { invoke } from '@tauri-apps/api/core'
import { open } from '@tauri-apps/plugin-dialog'
import { ArrowLeft, FolderOpen, Globe, LoaderCircle, Search, X } from 'lucide-vue-next'
import ChoiceMenu from './ChoiceMenu.vue'
import { languageName, type CachedSubtitle, type Details, type Selection } from './domain'

import { aggregateSubtitles, episodeTags, matchesEpisode, searchLanguage, serverLanguage, subtitleIdentity, subtitleDisplay, subtitleGroup, subtitleLanguages, subtitleTerm, type SubtitleProfile, type SubtitleHit as Candidate } from './subtitleSearch'

interface SubtitleFile { index:number; name:string }
const props=defineProps<{generation:number,item:Selection,preferred:string,duration:number,profile:SubtitleProfile}>()
const emit=defineEmits<{back:[],close:[],applied:[choice:CachedSubtitle,track:number]}>()
const {t,locale}=useI18n()
const identity=subtitleIdentity(props.item)
let initialQuery=identity.query
const episode=ref(identity.episode)
const query=ref(initialQuery)
const directory=ref(localStorage.getItem('subtitleDirectory')??'')
const results=ref<Candidate[]>([])
const files=ref<SubtitleFile[]>([])
const selected=ref<Candidate>()
const matched=ref('')
const applying=ref(false)
const searching=ref(false)
const lastQuery=ref('')
const limit=ref(24)
let revision=0
const notice=ref('')
const applyError=ref('')
const language=ref(searchLanguage(props.preferred,locale.value))
const remote=ref<Candidate[]>([])
const fetchingRemote=ref(false)
const requestedEpisode=computed(()=>episodeTags(lastQuery.value)[0]??episode.value)
const aggregate=computed(()=>aggregateSubtitles([...remote.value,...results.value],props.duration,requestedEpisode.value,props.profile))
const names=computed(()=>new Intl.DisplayNames([locale.value],{type:'language'}))
const languages=computed(()=>{
  const codes=new Set(['zh','zh-Hant','en','ja','ko',...aggregate.value.flatMap(item=>item.codes)])
  return [...Array.from(codes,value=>({value,label:displayLanguage(value)})),{value:'all',label:t('all')}]
})
const visibleResults=computed(()=>aggregate.value.filter(item=>language.value==='all'||item.codes.includes(language.value)))
const displayedResults=computed(()=>visibleResults.value.slice(0,limit.value).map(item=>({...item,...subtitleDisplay(item)})))
const visibleFiles=computed(()=>files.value.filter(file=>{
  const codes=subtitleLanguages('',file.name)
  return matchesEpisode(file.name,requestedEpisode.value) && (!codes.length || language.value==='all' || codes.includes(language.value))
}))
const busy=computed(()=>searching.value || fetchingRemote.value)
let remoteRevision=0

/** 对应现有首选字幕名称，区分简体、繁体与中英双语。 */
function displayLanguage(value:string) {
  switch (value) {
    case 'zh': return '简体中文'
    case 'zh-Hant': return '繁體中文'
    default: return languageName(value,names.value)||t('unknown')
  }
}

/** 只为当前片名查询服务器；手输其他关键词时不混入当前影片的命中。 */
async function searchRemote(current:number) {
  const request=++remoteRevision
  const code=serverLanguage(language.value)
  fetchingRemote.value=false
  if (!code || directory.value || !props.item.key.startsWith('video:') || lastQuery.value!==initialQuery.trim()) {
    return
  }
  fetchingRemote.value=true
  try {
    const found=await invoke<Candidate[]>('remote_subtitles',{generation:props.generation,language:code})
    if (current===revision && request===remoteRevision) {
      remote.value=found.map(entry=>({...entry,provider:'remote'}))
    }
  } catch {
    if (current===revision && request===remoteRevision) {
      remote.value=[]
    }
  } finally {
    if (current===revision && request===remoteRevision) {
      fetchingRemote.value=false
    }
  }
}

/** 本地目录与网络检索互斥，切换回在线模式要显式点击，目录名不发给网络服务。 */
async function switchDirectory(local:boolean) {
  const path=local?await open({directory:true,multiple:false,title:t('switchFolder')}):''
  if (path===null) {
    return
  }
  directory.value=path
  localStorage.setItem('subtitleDirectory',path)
  revision++
  searching.value=false
  results.value=[]
  selected.value=undefined
  void search()
}

/** 只展示实际提供下载的服务，不从文件名推断。 */
function sourceLabel(item:Candidate) {
  switch (item.provider) {
    case 'remote': return item.service||t('sourceSubtitles')
    case 'open': return 'OpenSubtitles'
    case 'xunlei': return t('xunleiSubtitles')
    default: return item.path?t('folderSub'):'ASSRT'
  }
}

/** 真实下载服务与文件中的字幕组标记分开显示。 */
function attribution(item:Candidate & {codes:string[]}) {
  const group=subtitleGroup(item.name+' '+item.release)
  const source=sourceLabel(item)
  const chinese=item.codes.includes('zh') && item.codes.includes('zh-Hant')
  const labels=item.codes.filter(code=>!chinese || code!=='zh-Hant').map(code=>chinese && code==='zh'?t('chinese'):displayLanguage(code))
  return [group && !source.includes(group)?group:'',labels.join(' / '),source].filter(Boolean).join(' · ')
}

/** 每家服务独立回填，改词或切换目录后丢弃旧响应。 */
async function searchPublic(provider:'open'|'xunlei',term:string,current:number) {
  const [title,entries]=await invoke<[string,Candidate[]]>('public_subtitles',{provider,generation:props.generation,query:term,episode:requestedEpisode.value})
  if (current!==revision) {
    return
  }
  if (entries.length && (provider==='xunlei' || !matched.value)) {
    matched.value=title
  }
  results.value.push(...entries.map(entry=>({...entry,provider})))
}

/** 并行检索免密源和已配置过的补充源，单个服务失败不覆盖其他来源。 */
async function search() {
  const term=query.value.trim()
  if (applying.value || !term || searching.value && term===lastQuery.value) {
    return
  }
  const current=++revision
  searching.value=true
  lastQuery.value=term
  limit.value=24
  notice.value=''
  applyError.value=''
  selected.value=undefined
  matched.value=''
  results.value=[]
  remote.value=[]
  void searchRemote(current)
  const title=subtitleTerm(term)
  if (directory.value) {
    try {
      const entries=await invoke<{name:string,path:string}[]>('local_subtitles',{directory:directory.value,query:title,episode:requestedEpisode.value})
      if (current!==revision) {
        return
      }
      results.value=entries.map((entry,id)=>({...entry,id,release:'',language:''}))
      matched.value=directory.value.split(/[\\/]/).at(-1)??''
      notice.value=aggregate.value.length?'':'noSub'
    } catch {
      if (current===revision) {
        notice.value='subtitleUnavailable'
      }
    } finally {
      if (current===revision) {
        searching.value=false
      }
    }
    return
  }
  const domestic=searchPublic('xunlei',title,current)
  const primary=searchPublic('open',title,current)
  const extra=invoke<boolean>('subtitle_available').then(async configured=>{
    if (!configured || current!==revision) {
      return
    }
    const tag=requestedEpisode.value?.map(value=>String(value).padStart(2,'0'))
    const keyword=tag && !episodeTags(title).length?title+' S'+tag[0]+'E'+tag[1]:title
    const entries=await invoke<Candidate[]>('subtitle_search',{query:keyword})
    if (current===revision) {
      results.value.push(...entries)
    }
    return true
  })
  const [domesticStatus,openStatus,extraStatus]=await Promise.allSettled([domestic,primary,extra])
  if (current!==revision) {
    return
  }
  if (!aggregate.value.length) {
    const responded=domesticStatus.status==='fulfilled' || openStatus.status==='fulfilled' || (extraStatus.status==='fulfilled' && extraStatus.value)
    notice.value=responded?'noSub':'error.network'
  }
  searching.value=false
}

/** 单文件一键加载，字幕包先选分集；只持久化缓存标识。 */
async function choose(entry:Candidate,file?:SubtitleFile) {
  if (applying.value) {
    return
  }
  applying.value=true
  applyError.value=''
  try {
    if (entry.path) {
      const track=await invoke<number>('attach',{path:entry.path,generation:props.generation})
      emit('applied',{id:entry.id,index:0,name:entry.name,path:entry.path},track)
      emit('close')
      return
    }
    if (!file && !entry.provider) {
      files.value=await invoke<SubtitleFile[]>('subtitle_files',{id:entry.id})
      if (!files.value.length) {
        applyError.value='noSub'
        return
      }
      selected.value=entry
      return
    }
    const choice={id:entry.id,index:file?.index??0,name:file?.name??entry.name,provider:entry.provider}
    const [id,track]=await invoke<[number,number]>('subtitle_apply',{...choice,generation:props.generation})
    emit('applied',{...choice,id},track)
    emit('close')
  } catch (error) {
    switch (error) {
      case 'cancelled': return
      case 'quota': applyError.value='error.quota'; break
      case 'network':
      case 'server': applyError.value='subServiceFailed'; break
      case 'protocol': applyError.value='subInvalid'; break
      case 'storage': applyError.value='subCacheFailed'; break
      case 'tooLarge': applyError.value='subTooLarge'; break
      default: applyError.value='subDownloadFailed'
    }
  } finally {
    applying.value=false
  }
}

watch(query,()=>{
  revision++
  remoteRevision++
  fetchingRemote.value=false
  lastQuery.value=''
  remote.value=[]
  searching.value=false
  results.value=[]
  matched.value=''
  selected.value=undefined
  notice.value=''
  applyError.value=''
})
/** 旧版只有集号的记录从片库补齐，不覆盖用户已开始输入的修正词。 */
async function autoSearch() {
  const item=props.item
  const current=revision
  if (!directory.value && item.id && item.key.startsWith('video:') && item.episode!==undefined && !item.seriesName) {
    const details=await invoke<Details>('item_details',{id:item.id,key:item.key}).catch(()=>undefined)
    if (revision!==current) {
      return
    }
    const feature=details?.[0]
    if (feature?.seriesName) {
      initialQuery=feature.seriesName
      episode.value=[feature.seasonNumber??item.seasonNumber??1,item.episode]
      query.value=initialQuery
      await nextTick()
      if (query.value!==initialQuery) {
        return
      }
    }
  }
  if (!query.value.trim()) {
    await searchRemote(current)
    if (!remote.value.length && current===revision) {
      notice.value='noSub'
    }
    return
  }
  await search()
}

onMounted(autoSearch)
onBeforeUnmount(()=>{
  revision++
  remoteRevision++
})
watch(language,(current,previous)=>{
  applyError.value=''
  limit.value=24
  if (current!=='all' && serverLanguage(current)!==serverLanguage(previous)) {
    remote.value=[]
    void searchRemote(revision)
  }
})
</script>

<template>
    <section class="search-page" data-testid="online-panel" :aria-busy="busy">
      <div class="row panel-head">
        <button :aria-label="t('goBack')" data-testid="back-subs" @click="selected?selected=undefined:emit('back')"><ArrowLeft/></button>
        <strong class="spacer">{{t('findSubs')}}</strong>
        <small v-if="requestedEpisode">S{{requestedEpisode[0]}} · E{{requestedEpisode[1]}}</small>
        <button v-if="directory" :disabled="applying" :aria-label="t('webSub')" @click="switchDirectory(false)"><Globe/></button>
        <button :disabled="applying" :aria-pressed="!!directory" :aria-label="t('switchFolder')" @click="switchDirectory(true)"><FolderOpen/></button>
        <button :aria-label="t('close')" data-testid="close-online" @click="emit('close')"><X/></button>
      </div>
      <form class="row sub-search" role="search" @submit.prevent="search">
        <Search/><input v-model="query" data-testid="subtitle-query" :aria-label="t('subHint')" :placeholder="t('subHint')" :disabled="applying" type="search" required maxlength="180"/>
        <button :disabled="applying || searching && query.trim()===lastQuery || !query.trim()" data-testid="search-subs">{{t('search')}}</button>
      </form>
      <div v-if="applyError" class="sub-status" role="alert">{{t(applyError)}}</div>
      <div v-else-if="applying || !aggregate.length && (notice || busy)" class="sub-status" role="status">
        <LoaderCircle v-if="busy || applying"/>{{busy || applying?t('loading'):t(notice)}}
      </div>
      <div v-if="selected" class="sub-results">
        <small v-if="!visibleFiles.length" role="status">{{t('noSub')}}</small>
        <button v-for="file in visibleFiles" :key="file.index" :disabled="applying" class="candidate" :title="file.name" @click="choose(selected,file)"><span class="cut">{{file.name}}</span></button>
      </div>
      <template v-else-if="aggregate.length || lastQuery && !busy">
        <div class="row sub-filter">
          <small class="cut spacer" :title="matched">{{matched}}</small>
          <small v-if="visibleResults.length">{{limit<visibleResults.length?limit+' / ':''}}{{visibleResults.length}}</small>
          <ChoiceMenu v-if="languages.length>1" v-model="language" compact test-id="sub-language" :options="languages" :label="t('subLanguage')"/>
        </div>
        <div v-if="aggregate.length && !visibleResults.length" class="sub-status" data-testid="no-language" role="status">{{busy?t('loading'):t('noLanguage')}}</div>
        <div v-if="visibleResults.length" :key="language" class="sub-results">
          <button v-for="result in displayedResults" :key="(result.provider??'assrt')+result.id" data-testid="sub-result" :data-languages="result.codes.join(' ')" :data-provider="result.provider??(result.path?'local':'assrt')" :disabled="applying" class="candidate" :title="result.name" @click="choose(result)">
            <span class="row"><span class="cut spacer">{{result.title}}</span><small v-if="result.format" class="sub-format">{{result.format}}</small></span>
            <small class="cut">{{attribution(result)}}</small>
          </button>
        </div>
        <button v-if="limit<visibleResults.length" class="sub-more" :disabled="applying" @click="limit+=24">{{t('more')}}</button>
      </template>
    </section>
</template>
