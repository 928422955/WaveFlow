<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { invoke } from '@tauri-apps/api/core'
import { backgroundFailure, subtitleDirectory } from '@/features/settings/model/settings'
import { learnChoice, seasonRank } from '../model/seasonPreference'
import { ArrowLeft, Eye, LoaderCircle, Search, X } from 'lucide-vue-next'
import SubtitleTranscript from './SubtitleTranscript.vue'
import SubtitleFormatMenu from './SubtitleFormatMenu.vue'
import { useXunleiSearch } from '../composables/useXunleiSearch'
import { reviewed, reviewScope, rateSubtitle } from '../model/subtitleReviews'
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import { languageName, subtitleFormat, type CachedSubtitle, type Details, type Selection } from '@/shared/media/domain'

import { aggregateSubtitles, episodeTags, matchesEpisode, matchesSubtitleLanguage, searchLanguage, serverLanguage, subtitleIdentity, subtitleDisplay, subtitleGroup, subtitleLanguages, subtitleTerm, xunleiQuery, type SubtitleProfile, type SubtitleHit as Candidate } from '../model/subtitleSearch'

interface SubtitleFile { index:number; name:string }
const props=defineProps<{generation:number,item:Selection,preferred:string,duration:number,position:number,profile:SubtitleProfile}>()
const emit=defineEmits<{back:[],close:[],applied:[choice:CachedSubtitle,track:number]}>()
const {t,locale}=useI18n()
const identity=subtitleIdentity(props.item)
const directory=subtitleDirectory(localStorage)
let initialQuery=directory?identity.query:xunleiQuery(props.item,identity)
const episode=ref(identity.episode)
const query=ref(initialQuery)
const results=ref<Candidate[]>([])
const domesticHits=ref<Candidate[]>([])
const files=ref<SubtitleFile[]>([])
const selected=ref<Candidate>()
const preview=ref<{entry:Candidate;file?:SubtitleFile;choice:CachedSubtitle}>()
const page=ref<HTMLElement>()
let scrollTop=0
const matched=ref('')
const applying=ref(false)
const searching=ref(false)
const lastQuery=ref('')
const limit=ref(24)
let revision=0
const notice=ref('')
const applyError=ref('')
const language=ref(searchLanguage(props.preferred,locale.value))
const remoteLanguage=ref(language.value)
const localFilters=['bilingual','untagged']
const format=ref('all')
const remote=ref<Candidate[]>([])
const fetchingRemote=ref(false)
const requestedEpisode=computed(()=>episodeTags(lastQuery.value)[0]??episode.value)
const scope=ref('')
const preference=computed(()=>lastQuery.value===initialQuery.trim()?seasonRank(localStorage,props.item,props.duration):undefined)
const aggregate=computed(()=>aggregateSubtitles(reviewed([...remote.value,...domesticHits.value,...results.value],scope.value),props.duration,requestedEpisode.value,props.profile,preference.value))
const names=computed(()=>new Intl.DisplayNames([locale.value],{type:'language'}))
const languages=computed(()=>{
  const groups=selected.value?files.value.map(file=>subtitleLanguages('',file.name)):aggregate.value.map(item=>item.codes)
  const codes=new Set(['zh','zh-Hant','en','ja','ko',...groups.flat()])
  const options=Array.from(codes,value=>({value,label:displayLanguage(value)}))
  const filters=localFilters.filter(value=>language.value===value || groups.some(tags=>matchesSubtitleLanguage(tags,value)))
  return [...options,...filters.map(value=>({value,label:t('subFilter.'+value)})),{value:'all',label:t('all')}]
})
const languageResults=computed(()=>aggregate.value.filter(item=>matchesSubtitleLanguage(item.codes,language.value)))
const visibleResults=computed(()=>format.value==='all'?languageResults.value:
  languageResults.value.filter(item=>subtitleFormat(item.name)===format.value))
const displayedResults=computed(()=>visibleResults.value.slice(0,limit.value).map(item=>({...item,...subtitleDisplay(item)})))
const visibleFiles=computed(()=>files.value.filter(file=>{
  if (format.value!=='all' && subtitleFormat(file.name)!==format.value) {
    return false
  }
  const codes=subtitleLanguages('',file.name)
  const unspecified=!codes.length && !localFilters.includes(language.value)
  return matchesEpisode(file.name,requestedEpisode.value) && (unspecified || matchesSubtitleLanguage(codes,language.value))
}))
const busy=computed(()=>searching.value || fetchingRemote.value)
const domestic=useXunleiSearch(props.generation,publishDomestic)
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
  const code=serverLanguage(remoteLanguage.value)
  fetchingRemote.value=false
  if (!code || directory || !props.item.key.startsWith('video:') || lastQuery.value!==initialQuery.trim()) {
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

/** 只替换迅雷原始候选，失去最后一个可见副本时才重置当前筛选。 */
function publishDomestic(title:string,entries:Candidate[]) {
  const hadMatches=visibleResults.value.length>0
  const list=page.value?.querySelector<HTMLElement>('.sub-results')
  const top=list?.scrollTop
  domesticHits.value=entries
  if (entries.length) {
    matched.value=title
  }
  if (format.value==='all' && hadMatches && !visibleResults.value.length && language.value!=='all') {
    language.value='all'
    return
  }
  if (list && top) {
    void nextTick(()=>{
      if (list.isConnected) {
        list.scrollTop=top
      }
    })
  }
}

/** 其他公开来源独立回填，不等待迅雷检查。 */
async function searchOpen(term:string,current:number) {
  const [title,entries]=await invoke<[string,Candidate[],boolean]>('public_subtitles',{provider:'open',generation:props.generation,query:term,episode:requestedEpisode.value})
  if (current!==revision) {
    return
  }
  if (entries.length && !matched.value) {
    matched.value=title
  }
  results.value.push(...entries.map(entry=>({...entry,provider:'open' as const})))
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
  domesticHits.value=[]
  remote.value=[]
  void searchRemote(current)
  const keyword=subtitleTerm(term)
  const title=term===initialQuery && !episode.value?subtitleTerm(identity.query):keyword
  if (directory) {
    try {
      const entries=await invoke<{name:string,path:string}[]>('local_subtitles',{directory,query:title,episode:requestedEpisode.value})
      if (current!==revision) {
        return
      }
      results.value=entries.map((entry,id)=>({...entry,id,release:'',language:''}))
      matched.value=directory.split(/[\\/]/).at(-1)??''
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
  const inspection=domestic.search(keyword,requestedEpisode.value)
  const primary=searchOpen(title,current)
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
  const [domesticStatus,openStatus]=await Promise.allSettled([inspection,primary,extra])
  if (current!==revision) {
    return
  }
  if (!aggregate.value.length) {
    const responded=domesticStatus.status==='fulfilled' && openStatus.status==='fulfilled'
    notice.value=responded?'noSub':'error.network'
  }
  searching.value=false
}

/** 从预览返回原来的候选，结果重新排序后仍按服务与文件定位焦点。 */
async function back() {
  const active=preview.value
  if (!active) {
    if (selected.value) {
      selected.value=undefined
      return
    }
    emit('back')
    return
  }
  preview.value=undefined
  await nextTick()
  const list=page.value?.querySelector<HTMLElement>('.sub-results')
  if (!list) {
    return
  }
  list.scrollTop=scrollTop
  const row=active.file?visibleFiles.value.findIndex(file=>file.index===active.file?.index)
    :displayedResults.value.findIndex(item=>item.id===active.entry.id && item.provider===active.entry.provider)
  const trigger=list.children[row]?.querySelector<HTMLButtonElement>('.cue-preview')
  trigger?.focus({preventScroll:true})
  trigger?.scrollIntoView({block:'nearest'})
}

defineExpose({back})

/** 预览若回退到可用副本，后续应用及评价都沿用真实文件；失败则返回可重试的列表。 */
async function previewResolved(id?:number) {
  const active=preview.value
  if (!active || active.entry.provider!=='xunlei') {
    return
  }
  if (id!==undefined) {
    active.choice.id=id
    active.entry={...active.entry,id}
  }
  await domestic.refresh().catch(()=>{})
  if (id===undefined && preview.value===active) {
    await back()
    applyError.value=domesticHits.value.some(hit=>hit.id===active.entry.id)?'subDownloadFailed':'subInvalid'
  }
}

/** 单文件一键加载，字幕包先选分集；只持久化缓存标识。 */
async function choose(entry:Candidate,file?:SubtitleFile,previewOnly=false) {
  if (applying.value) {
    return
  }
  applying.value=true
  applyError.value=''
  const current=revision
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
    if (previewOnly) {
      scrollTop=page.value?.querySelector('.sub-results')?.scrollTop??0
      preview.value={entry,file,choice}
      return
    }
    const request=entry.provider==='xunlei'?domestic.request.value:undefined
    const [id,track]=await invoke<[number,number]>('subtitle_apply',{...choice,generation:props.generation,request})
    if (current!==revision) {
      return
    }
    if (lastQuery.value===initialQuery.trim()) {
      try {
        learnChoice(localStorage,props.item,{...entry,name:choice.name},props.duration,props.profile)
      } catch {
        backgroundFailure('subtitles')
      }
    }
    emit('applied',{...choice,id},track)
    emit('close')
  } catch (error) {
    if (entry.provider==='xunlei' && current===revision && error!=='cancelled') {
      await domestic.refresh().catch(()=>{})
    }
    if (current!==revision) {
      return
    }
    preview.value=undefined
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
  domestic.cancel()
  domesticHits.value=[]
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
  if (!directory && item.id && item.key.startsWith('video:') && item.episode!==undefined && !item.seriesName) {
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

/** 评价只影响本机同片排序，刷新当前候选，不再次请求服务器。 */
function vote(value:-1|1) {
  if (preview.value && scope.value) {
    const item=preview.value.entry
    item.vote=rateSubtitle(scope.value,item,value)
    results.value=results.value.slice()
  }
}

onMounted(()=>{
  if (!directory) {
    void reviewScope(props.generation).then(key=>{scope.value=key})
  }
  void autoSearch()
})
onBeforeUnmount(()=>{
  domestic.cancel()
  revision++
  remoteRevision++
})
watch([format,language],()=>{
  applyError.value=''
  limit.value=24
})
watch(language,current=>{
  if (!serverLanguage(current)) {
    return
  }
  const previous=remoteLanguage.value
  remoteLanguage.value=current
  if (serverLanguage(current)!==serverLanguage(previous)) {
    remote.value=[]
    void searchRemote(revision)
  }
})
</script>

<template>
    <section ref="page" class="search-page" data-testid="online-panel" :aria-busy="busy">
      <SubtitleTranscript v-if="preview" :candidate="preview.choice" :position="position" :language="localFilters.includes(language)?remoteLanguage:language" :delay="0"
        :request="preview.entry.provider==='xunlei'?domestic.request.value:undefined" @resolved="previewResolved"
        :generation="generation" :busy="applying" :can-rate="!!scope && !preview.file" :vote="preview.entry.vote"
        @rate="vote" @apply="choose(preview.entry,preview.file)" @back="back" @close="emit('close')"/>
      <template v-else>
      <div class="row panel-head">
        <button :aria-label="t('goBack')" data-testid="back-subs" @click="back"><ArrowLeft/></button>
        <strong class="spacer">{{t('findSubs')}}</strong>
        <small v-if="requestedEpisode">S{{requestedEpisode[0]}} · E{{requestedEpisode[1]}}</small>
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
      <div v-if="selected || aggregate.length || lastQuery && !busy" class="row sub-filter">
        <small class="cut spacer" :title="matched">{{matched}}</small>
        <small v-if="selected">{{visibleFiles.length}}</small>
        <small v-else-if="visibleResults.length">{{limit<visibleResults.length?limit+' / ':''}}{{visibleResults.length}}</small>
        <SubtitleFormatMenu v-model="format" test-id="sub-format"/>
        <ChoiceMenu v-if="languages.length>1" v-model="language" compact test-id="sub-language" :options="languages" :label="t('subLanguage')"/>
      </div>
      <div v-if="selected" :key="format+language" class="sub-results">
        <small v-if="!visibleFiles.length" role="status">{{t('noSub')}}</small>
        <div v-for="file in visibleFiles" :key="file.index" class="sub-hit">
          <button :disabled="applying" class="candidate" :title="file.name" @click="choose(selected,file)"><span class="cut">{{file.name}}</span></button>
          <button :disabled="applying" class="cue-preview" :aria-label="t('cuePreview')" :title="t('cuePreview')" @click="choose(selected,file,true)"><Eye/></button>
        </div>
      </div>
      <template v-else-if="aggregate.length || lastQuery && !busy">
        <div v-if="aggregate.length && !languageResults.length" class="sub-status" data-testid="no-language" role="status">{{busy?t('loading'):t('noLanguage')}}</div>
        <div v-else-if="languageResults.length && !visibleResults.length" class="sub-status" data-testid="no-format" role="status">{{busy?t('loading'):t('noFormat',{format:format.toUpperCase()})}}</div>
        <div v-if="visibleResults.length" :key="format+language" class="sub-results">
          <div v-for="result in displayedResults" :key="(result.provider??'assrt')+result.id" class="sub-hit">
            <button data-testid="sub-result" :data-languages="result.codes.join(' ')" :data-provider="result.provider??(result.path?'local':'assrt')" :disabled="applying" class="candidate" :title="result.name" @click="choose(result)">
              <span class="row"><span class="cut spacer">{{result.title}}</span><small v-if="result.format" class="sub-format">{{result.format}}</small></span>
              <small class="cut">{{result.vote?t(result.vote===1?'cueGood':'cueBad')+' · ':''}}{{attribution(result)}}</small>
            </button>
            <button v-if="result.provider" :disabled="applying" class="cue-preview" data-testid="preview-sub" :aria-label="t('cuePreview')" :title="t('cuePreview')" @click="choose(result,undefined,true)"><Eye/></button>
          </div>
        </div>
        <button v-if="limit<visibleResults.length" class="sub-more" :disabled="applying" @click="limit+=24">{{t('more')}}</button>
      </template>
      </template>
    </section>
</template>
