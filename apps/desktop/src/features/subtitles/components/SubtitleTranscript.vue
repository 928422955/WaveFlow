<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { useI18n } from 'vue-i18n'
import { invoke } from '@tauri-apps/api/core'
import { ArrowLeft, LocateFixed, RotateCcw, Search, ThumbsUp, ThumbsDown, X } from 'lucide-vue-next'
import DialogueSearch from './DialogueSearch.vue'
import { highlightDialogue } from '../model/dialogueSearch'
import { clock, type CachedSubtitle, type Snapshot } from '@/shared/media/domain'
import DialogueAlignment from './DialogueAlignment.vue'

interface Cue {start:number;end:number;text:string}
interface Anchor {start:number;offset:number}
const props=defineProps<{generation:number;position:number;delay:number;language:string;track?:number;playback?:Snapshot;calibrated?:boolean;candidate?:CachedSubtitle;request?:string;busy?:boolean;canRate?:boolean;vote?:-1|1}>()
const emit=defineEmits<{back:[],close:[],seek:[seconds:number],delay:[seconds:number],apply:[],resolved:[id?:number],rate:[vote:-1|1],feedback:[message:string]}>()
const anchor=defineModel<Anchor>('anchor')
const modes=['syncAll','syncDrift','syncCut'] as const
const mode=ref<typeof modes[number]>(anchor.value?'syncDrift':'syncAll')
const editing=ref(false)
const saved=ref(false)
const warning=ref('')
const {t}=useI18n()
const cues=shallowRef<Cue[]>([])
const pane=ref<HTMLElement>()
const searching=ref(false)
const searchButton=ref<HTMLButtonElement>()
const query=ref('')
const match=ref<number>()
const returnButton=ref<HTMLButtonElement>()
const offset=ref(0)
const previous=ref<number>()
const pending=ref(true)
const failed=ref(false)
const rowHeight=58
const first=computed(()=>Math.max(0,Math.floor(offset.value/rowHeight)-3))
const visible=computed(()=>cues.value.slice(first.value,first.value+18).map(line=>({
  ...line,parts:query.value.trim()?highlightDialogue(line.text,query.value):undefined
})))
const time=computed(()=>props.position-props.delay)
const alignmentKey=computed(()=>{
  const state=props.playback
  if (!state?.loaded || state.failed || state.ended || (state.network && (!state.paused || state.conserve || state.cache<8)) || state.duration<135 || state.buffering ||
    state.seeking || state.avsync==null || Math.abs(state.avsync)>0.1 || props.calibrated || cues.value.length<24) {
    return
  }
  const audio=state.tracks.find(track=>track.kind==='audio' && track.selected && !track.external)
  if (audio) {
    return [props.generation,props.track,props.delay,audio.id,state.audioDelay,state.network?props.position:''].join(':')
  }
})
let active=true
onBeforeUnmount(()=>{active=false})

/** 初次打开时定位到当前对白；用户滚动后不强行跟随播放位置。 */
async function load() {
  returnButton.value?.focus({preventScroll:true})
  try {
    const context={generation:props.generation,language:props.language}
    if (props.candidate) {
      const [id,lines]=await invoke<[number,Cue[]]>('subtitle_preview',{...context,...props.candidate,request:props.request})
      if (!active) {
        return
      }
      cues.value=lines
      emit('resolved',id)
    } else {
      cues.value=await invoke<Cue[]>('subtitle_dialogue',{...context,track:props.track})
      if (props.calibrated) {
        saved.value=await invoke<boolean>('timeline_saved',{...context,track:props.track}).catch(()=>false)
      }
    }
  } catch {
    failed.value=true
    if (active && props.candidate) {
      emit('resolved')
    }
  } finally {
    pending.value=false
  }
  await nextTick()
  locate()
}

function locate(result?:number) {
  match.value=result
  const index=result??cues.value.findIndex(line=>line.end>time.value)
  if (pane.value) {
    offset.value=Math.max(0,(index<0?cues.value.length-1:index)*rowHeight-pane.value.clientHeight/2+rowHeight/2)
    pane.value.scrollTop=offset.value
    offset.value=pane.value.scrollTop
  }
}

async function closeSearch() {
  query.value=''
  searching.value=false
  await nextTick()
  locate()
  searchButton.value?.focus({preventScroll:true})
}

function escapeSearch(event:KeyboardEvent) {
  if (searching.value && !event.isComposing) {
    event.preventDefault()
    event.stopPropagation()
    void closeSearch()
  }
}

/** 切换校准方式时放弃未完成的锚点，不影响已经应用的时间轴。 */
function selectMode(value:typeof modes[number]) {
  if (mode.value!==value) {
    anchor.value=undefined
    mode.value=value
    warning.value=''
  }
}

/** 只有播放器成功切换副本后才刷新对白，失败时仍可继续使用旧时间轴。 */
async function revise(edit:'undo'|'reset'|{apply:{first:Anchor;second?:Anchor}}) {
  if (editing.value || !props.track) {
    return
  }
  editing.value=true
  warning.value=''
  const session={generation:props.generation,track:props.track,language:props.language}
  try {
    const active=await invoke<boolean>('subtitle_calibrate',{...session,edit})
    saved.value=active && edit==='undo' && await invoke<boolean>('timeline_saved',session).catch(()=>false)
    previous.value=undefined
    anchor.value=undefined
    if (edit==='reset' && props.delay) {
      emit('delay',0)
    }
    emit('feedback',active?(saved.value?'syncStored':'syncSaved'):'syncResetDone')
    cues.value=await invoke<Cue[]>('subtitle_dialogue',session)
  } catch (error) {
    switch (error) {
      case 'cancelled': break
      case 'invalid': warning.value='syncInvalid'; break
      case 'tooLarge': warning.value='syncLimit'; break
      default: warning.value='adjustError'
    }
  } finally {
    editing.value=false
  }
}

/** 整片使用绝对延迟，分段和两点模式仅校正扣除已有延迟后的差值。 */
function applyOffset(value:number) {
  previous.value=props.delay
  emit('delay',value)
}

function applyDrift({first,last,duration}:{first:number;last:number;duration:number}) {
  void revise({apply:{
    first:{start:0,offset:first-props.delay},
    second:{start:duration,offset:last-props.delay}
  }})
}

function align(start:number) {
  warning.value=''
  if (mode.value==='syncAll') {
    applyOffset(props.position-start)
    return
  }
  const point={start,offset:time.value-start}
  if (mode.value==='syncCut') {
    void revise({apply:{first:point}})
    return
  }
  if (!anchor.value) {
    anchor.value=point
    return
  }
  void revise({apply:{first:anchor.value,second:point}})
}

/** 只撤销最近一次校准，不清除当前影片原有的偏移设置。 */
function undo() {
  warning.value=''
  if (anchor.value) {
    anchor.value=undefined
    return
  }
  if (previous.value!==undefined) {
    emit('delay',previous.value)
    previous.value=undefined
    return
  }
  if (props.calibrated) {
    void revise('undo')
  }
}

async function saveTimeline() {
  if (!props.track || editing.value || saved.value) {
    return
  }
  editing.value=true
  warning.value=''
  try {
    saved.value=await invoke<boolean>('subtitle_timeline',{
      generation:props.generation,track:props.track,language:props.language,save:true
    })
  } catch (error) {
    if (error!=='cancelled') {
      warning.value=error==='missing'?'syncIdentityMissing':'adjustError'
    }
  } finally {
    editing.value=false
  }
}

onMounted(load)
</script>

<template>
  <section class="track-root" data-testid="transcript" @keydown.esc.capture="escapeSearch">
    <DialogueSearch v-if="searching" v-model="query" :lines="cues" @locate="locate"
      @jump="emit('seek',cues[$event].start+delay)" @close="closeSearch"/>
    <div v-else class="panel-head">
      <button ref="returnButton" data-testid="dialogue-back" :aria-label="t('goBack')" @click="emit('back')"><ArrowLeft/></button>
      <strong class="spacer cut">{{t(candidate?'cuePreview':'dialogue')}}</strong>
      <button v-if="!candidate && !failed && cues.length" ref="searchButton" :disabled="editing" data-testid="find-dialogue"
        :aria-label="t('findDialogue')" :title="t('findDialogue')" @click="searching=true"><Search/></button>
      <small v-if="!candidate">{{delay>0?'+':''}}{{delay.toFixed(1)}} {{t('secondUnit')}}</small>
      <button v-if="previous!==undefined || anchor || calibrated" :disabled="editing" data-testid="undo-align" :aria-label="t('undoAlign')" :title="t('undoAlign')" @click="undo"><RotateCcw/></button>
      <button :aria-label="t('close')" @click="emit('close')"><X/></button>
    </div>
    <div v-if="!searching && !candidate && !failed && !pending" class="sync-modes" role="group" :aria-label="t('dialogue')">
      <button v-for="item in modes" :key="item" :data-testid="item" :aria-pressed="mode===item" :disabled="editing" @click="selectMode(item)">{{t(item)}}</button>
    </div>
    <small v-if="!searching && mode==='syncAll' && playback?.network && !playback.paused && playback.duration>=135 && !calibrated && cues.length>=24">{{t('studio.pause')}}</small>
    <DialogueAlignment v-if="mode==='syncAll' && alignmentKey && track" v-show="!searching" :key="alignmentKey"
      :generation="generation" :track="track" :language="language" :delay="delay" @apply="applyOffset" @drift="applyDrift"/>
    <small v-if="!searching && (warning || mode==='syncDrift')" role="status" class="sync-hint">{{warning?t(warning):anchor?t('syncNext',{time:clock(anchor.start+delay)}):t('syncFirst')}}</small>
    <small v-if="failed || pending" role="status" class="sub-status">{{t(failed?'cueUnavailable':'loading')}}</small>
    <div v-else ref="pane" class="panel-scroll spacer" @scroll="offset=($event.currentTarget as HTMLElement).scrollTop">
      <div :style="{height:cues.length*rowHeight+'px',paddingTop:first*rowHeight+'px'}">
        <div v-for="(line,index) in visible" :key="first+index" class="cue" :class="{playing:searching?match===first+index:time>=line.start && time<line.end}">
          <component :is="candidate?'div':'button'" class="cue-body" :data-testid="'cue-'+(first+index)" :title="line.text" :data-start="line.start"
            @click="!candidate && emit('seek',line.start+delay)">
            <small>{{clock(line.start+delay)}}</small>
            <span v-if="line.parts">
              <template v-for="(part,partIndex) in line.parts" :key="partIndex">
                <mark v-if="partIndex%2">{{part}}</mark><template v-else>{{part}}</template>
              </template>
            </span>
            <span v-else>{{line.text}}</span>
          </component>
          <button v-if="!candidate && !searching" :data-testid="'align-'+(first+index)" :aria-label="t('alignHere')" :title="t('alignHere')"
            :disabled="editing || Math.abs((mode==='syncAll'?position:time)-line.start)>60" @click="align(line.start)"><LocateFixed/></button>
        </div>
      </div>
    </div>
    <div v-if="calibrated && !searching" class="row">
      <button class="restore spacer" data-testid="reset-align" :disabled="editing" @click="revise('reset')">{{t('syncReset')}}</button>
      <button class="accent spacer" data-testid="save-align" :aria-pressed="saved" :disabled="editing || saved" @click="saveTimeline">{{t(saved?'syncStored':'syncStore')}}</button>
    </div>
    <div v-if="candidate && !failed && !pending" class="row">
      <button v-if="canRate" data-testid="cue-good" :aria-label="t('cueGood')" :title="t('cueGood')" :aria-pressed="vote===1" @click="emit('rate',1)"><ThumbsUp/></button>
      <button v-if="canRate" data-testid="cue-bad" :aria-label="t('cueBad')" :title="t('cueBad')" :aria-pressed="vote===-1" @click="emit('rate',-1)"><ThumbsDown/></button>
      <button class="accent spacer" data-testid="apply-preview" :disabled="busy" @click="emit('apply')">{{t('applyCue')}}</button>
    </div>
  </section>
</template>

<style scoped>
.sync-modes { display:flex; padding:3px; border-radius:11px; background:#0003 }
.sync-modes button { flex:1; padding:6px 4px; border-radius:8px; font-size:12px }
.sync-modes button[aria-pressed=true] { background:#ffffff14 }
.sync-hint { padding:2px 8px; text-align:center }
.restore { color:var(--accent); font-size:13px }
.cue { display:flex; align-items:center; height:58px; border-radius:9px }
.playing { color:var(--accent); background:var(--tint) }
.cue mark { color:inherit; background:#ffad5040; border-radius:3px }
.cue .cue-body { display:grid; grid-template-columns:auto 1fr; align-items:center; gap:9px; flex:1; min-width:0; padding:8px; font-size:13px; text-align:left }
.cue-body small { font-variant-numeric:tabular-nums; color:var(--muted) }
.cue-body span { display:-webkit-box; -webkit-line-clamp:2; -webkit-box-orient:vertical; overflow:hidden; overflow-wrap:anywhere; line-height:18px }
.cue svg { width:16px; height:16px }
</style>
