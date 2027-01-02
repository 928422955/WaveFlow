<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { invoke } from '@tauri-apps/api/core'
import { getVersion } from '@tauri-apps/api/app'
import { open } from '@tauri-apps/plugin-dialog'
import { ArrowLeft, ChevronRight, CircleArrowUp, CirclePlay, Folder, Server, SlidersHorizontal, Subtitles, Trash2, AudioLines } from 'lucide-vue-next'
import WindowButtons from '@/components/WindowButtons.vue'
import EqualizerSettings from './EqualizerSettings.vue'
import CaptionSettings from './CaptionSettings.vue'
import ShaderSettings from './ShaderSettings.vue'
import DesktopSettings from './DesktopSettings.vue'
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import { byteSize } from '@/shared/media/playbackStats'
import { hideSpoilers } from '@/shared/media/spoilers'
import { audioRoute, channelChoices, modeChoices, outputKey } from '@/shared/media/audioRoute'
import { searchLanguage } from '@/features/subtitles/model/subtitleSearch'
import { commands, defaults, readShortcuts, type Command } from '../model/shortcuts'
import { availableOutput, bufferLimit, networkBuffers, seekSeconds, seekSteps, setting, subtitleDirectory, toggleSetting, type Section } from '../model/settings'

const section=defineModel<Section>({required:true})
defineEmits<{close:[]}>()
const {t,locale}=useI18n()
const pages=[
  ['general','settings.general',SlidersHorizontal],['sources','sources',Server],
  ['playback','settings.playback',CirclePlay],['av','settings.av',AudioLines],
  ['subs','settings.subs',Subtitles],['updates','updates.title',CircleArrowUp]
] as const
const heading=computed(()=>pages.find(([id])=>id===section.value)![1])
const back=ref<HTMLButtonElement>()
const colorsOpen=ref(false)
const shortcutsOpen=ref(false)
const shortcuts=ref(readShortcuts(localStorage.getItem('shortcuts')))
const recording=ref<Command>()
const conflict=ref<Command>()
const edited=computed(()=>commands.some(command=>shortcuts.value[command]!==defaults[command]))

/** 捕获单个字母，不拦截组合键和输入法；冲突时保留原绑定，退出键取消录入。 */
function captureShortcut(event:KeyboardEvent,command:Command) {
  if (recording.value!==command || event.isComposing || event.ctrlKey || event.altKey || event.metaKey || event.shiftKey) {
    return
  }
  if (event.key==='Escape') {
    event.preventDefault()
    recording.value=undefined
    return
  }
  if (!/^Key[A-Z]$/.test(event.code)) {
    return
  }
  event.preventDefault()
  const letter=event.code.slice(3)
  conflict.value=commands.find(other=>other!==command && shortcuts.value[other]===letter)
  if (conflict.value) {
    return
  }
  shortcuts.value[command]=letter
  localStorage.setItem('shortcuts',JSON.stringify(shortcuts.value))
  recording.value=undefined
}

/** 恢复字母快捷键，不改动播放步长或其他设置。 */
function resetShortcuts() {
  shortcuts.value={...defaults}
  localStorage.removeItem('shortcuts')
}
const version=ref('')
const audio=setting('preferredAudio','original')
const sub=setting('preferredSub','')
const speed=setting('speed','1')
const bufferMib=setting('bufferMib','0')
const bufferOptions=computed(()=>[
  {value:'0',label:t('autoBuffer')},{value:'1',label:t('smoothBuffer')},
  ...networkBuffers.map(size=>({value:String(size),label:size+' MiB'}))
])
const backStep=setting('backStep','10')
const forwardStep=setting('forwardStep','10')
const steps=computed(()=>seekSteps.map(count=>({value:String(count),label:t('settings.seconds',{count})})))
const caches=['artwork','subtitles'] as const
type CacheKind=typeof caches[number]
const sizes=reactive<Partial<Record<CacheKind,number>>>({})
const confirming=ref<CacheKind>()
const clearing=ref(false)
const cacheErrors=reactive(new Set<CacheKind>())
const device=setting('audioDevice','auto')
const devices=ref<[string,string][]>([])
const endpoint=computed(()=>availableOutput(device.value,devices.value))
const output=ref(audioRoute('auto',key=>localStorage.getItem(key),''))
watch(endpoint,target=>{
  output.value=audioRoute(target,key=>localStorage.getItem(key),'')
},{immediate:true})

/** 仅保存正在显示的端点，切换设备或暂时掉线不覆盖其他配置。 */
function saveOutput(key:'channels'|'nightMode'|'mode'|'eq'|'replayGain',value:string) {
  localStorage.setItem(outputKey(endpoint.value,key),value)
  output.value=audioRoute(endpoint.value,name=>localStorage.getItem(name),'')
}
const sdr=toggleSetting('sdr',false,true)
const decoder=setting('decoder','auto')
const softSubtitles=toggleSetting('softSubtitles')
const processingOpen=ref(false)
const processing=reactive([
  {id:'auto-deinterlace',label:'deinterlace',enabled:toggleSetting('autoDeinterlace',true)},
  {id:'reduce-banding',label:'reduceBanding',enabled:toggleSetting('reduceBanding')},
  {id:'hq-upscale',label:'hqUpscale',enabled:toggleSetting('hqUpscale')}
])
const matchRefresh=toggleSetting('matchRefresh')
const dimDisplays=toggleSetting('dimDisplays')
const playback=reactive([
  {id:'autoplay',label:'autoplay',hint:'settings.autoHintPlay',enabled:toggleSetting('autoplay',true)},
  {id:'preload-opening',label:'preloadOpening',hint:'preloadNotice',enabled:toggleSetting('preloadOpening')},
  {id:'hide-spoilers',label:'hideSpoilers',enabled:hideSpoilers},
  {id:'auto-intro',label:'autoIntro',enabled:toggleSetting('autoIntro')},
  {id:'local-openings',label:'localOpenings',hint:'localOpeningsHelp',enabled:toggleSetting('localOpenings')},
  {id:'community-markers',label:'communityMarkers',hint:'communityNotice',enabled:toggleSetting('introdb')}
])
const preset=setting('subPreset','standard')
const scale=setting('scale','1')
const autoSubs=toggleSetting('autoSubs')
const directory=setting('subtitleDirectory','')
const scope=setting('subtitleScope',subtitleDirectory(localStorage)?'local':'online')
const pickError=ref(false)
const languages=computed(()=>['en','ja','ko'].map((value,index)=>({value,label:t(['english','japanese','korean'][index])})))
const audioOptions=computed(()=>[{value:'original',label:t('original')},{value:'zh',label:t('chinese')},...languages.value])
const subOptions=computed(()=>[{value:'zh',label:'简体中文'},{value:'zh-Hant',label:'繁體中文'},...languages.value,{value:'off',label:t('off')}])
const deviceOptions=computed(()=>[{value:'auto',label:t('defaultDevice')},...devices.value.map(([value,label])=>({value,label:label||value}))])
const rates=[0.5,0.75,1,1.25,1.5,1.75,2].map(rate=>({value:String(rate),label:rate+'×'}))
const colors=reactive(['brightness','contrast','saturation'].map(key=>({key,value:setting(key,'0')})))
const presets=computed(()=>['standard','warm','serif','contrast','custom'].map(value=>({value,label:t(value==='custom'?'eq_custom':'subPresets.'+value)})))

/** 清理需要用户逐类确认；某类读取失败不影响其他类别。 */
async function readCache(kind:CacheKind,clear=false) {
  cacheErrors.delete(kind)
  if (clear) {
    clearing.value=true
  }
  try {
    sizes[kind]=await invoke<number>('cache_bytes',{kind,clear})
  } catch {
    cacheErrors.add(kind)
  } finally {
    if (clear) {
      clearing.value=false
      confirming.value=undefined
    }
  }
}

watch(section,current=>{
  confirming.value=undefined
  if (current==='general' && !clearing.value) {
    for (const kind of caches) {
      void readCache(kind)
    }
  }
},{immediate:true})

/** 选择成功才切换为仅本地；取消时保留原目录和搜索范围。 */
async function chooseFolder() {
  pickError.value=false
  try {
    const path=await open({directory:true,multiple:false,title:t('switchFolder')})
    if (path) {
      directory.value=path
      scope.value='local'
    }
  } catch {
    pickError.value=true
  }
}

/** 移除本地目录不自动开启联网匹配。 */
function removeFolder() {
  if (scope.value==='local') {
    autoSubs.value=false
  }
  directory.value=''
  scope.value='online'
}

watch(section,async current=>{
  if (current!=='av') {
    return
  }
  try {
    await invoke('prepare_player')
    const [,outputs]=await invoke<[string,[string,string][]]>('audio_devices',{})
    devices.value=outputs
  } catch {
    devices.value=[]
  }
},{immediate:true})

onMounted(async()=>{
  await nextTick()
  back.value?.focus({preventScroll:true})
  version.value=await getVersion()
})
</script>

<template>
  <section class="preferences" data-testid="settings-page" :aria-label="t('settings.title')">
    <aside>
      <header class="row" data-tauri-drag-region>
        <button ref="back" data-testid="settings-close" :aria-label="t('goBack')" @click="$emit('close')"><ArrowLeft/></button>
        <strong>{{t('settings.title')}}</strong>
      </header>
      <nav>
        <button v-for="[id,label,icon] in pages" :key="id" :data-testid="'settings-'+id" :aria-current="section===id?'page':undefined" @click="section=id">
          <component :is="icon"/>{{t(label)}}
        </button>
      </nav>
      <footer class="row"><img width="30" height="30" alt="" src="../../../../src-tauri/icons/icon.ico"/><div>WaveFlow<small>{{version}}</small></div></footer>
    </aside>
    <div class="settings-content">
      <header data-tauri-drag-region><WindowButtons/></header>
      <div class="row settings-heading"><h1 class="spacer">{{t(heading)}}</h1><slot v-if="section==='sources'" name="source-action"/></div>
      <div :key="section" class="settings-scroll">
        <div class="settings-inner">
          <template v-if="section==='general'">
            <small>{{t('settings.ui')}}</small>
            <slot name="general"/>
            <DesktopSettings :version="version"/>
            <small>{{t('settings.cache')}}</small>
            <div v-for="kind in caches" :key="kind" class="pref">
              <span>{{t('settings.'+kind)}}
                <small v-if="confirming===kind">{{t(kind==='artwork'?'settings.clearArt':'settings.clearSubs')}}</small>
                <small v-else>{{cacheErrors.has(kind)?t('settings.cacheError'):sizes[kind]===undefined?'…':byteSize(sizes[kind])}}</small>
              </span>
              <div v-if="confirming===kind" class="row">
                <button data-testid="cancel-clear-cache" :disabled="clearing" @click="confirming=undefined">{{t('cancel')}}</button>
                <button class="danger" data-testid="confirm-clear-cache" :disabled="clearing" @click="readCache(kind,true)">{{t('settings.clearCache')}}</button>
              </div>
              <button v-else-if="cacheErrors.has(kind)" @click="readCache(kind)">{{t('updates.retry')}}</button>
              <button v-else :data-testid="'clear-'+kind" :disabled="!sizes[kind] || clearing" @click="confirming=kind">{{t('settings.clear')}}</button>
            </div>
            <small>{{t('settings.about')}}</small>
            <div class="pref">{{t('updates.notes')}}<button class="pref-link" @click="section='updates'">{{version}}<ChevronRight/></button></div>
          </template>
          <slot v-else-if="section==='sources'" name="sources"/>
          <template v-else-if="section==='playback'">
            <template v-for="(option,index) in playback" :key="option.id">
              <small v-if="index===0 || option.id==='auto-intro'">{{t(index===0?'settings.continuous':'settings.skip')}}</small>
              <label class="pref auth-choice">
                <span>{{t(option.label)}}<small v-if="option.hint">{{t(option.hint)}}</small></span>
                <input v-model="option.enabled" type="checkbox" role="switch" :data-testid="option.id"/>
              </label>
            </template>
            <small>{{t('playbackDefaults')}}</small>
            <div class="pref"><span>{{t('settings.networkBuffer')}}<small>{{t('settings.bufferHint')}}</small></span><ChoiceMenu test-id="network-buffer" :model-value="String(bufferLimit(bufferMib))" :options="bufferOptions" :label="t('settings.networkBuffer')" @update:model-value="bufferMib=$event"/></div>
            <div class="pref"><span>{{t('defaultSpeed')}}<small>{{t('settings.speedHint')}}</small></span><ChoiceMenu v-model="speed" test-id="default-speed" :options="rates" :label="t('defaultSpeed')"/></div>
            <div class="pref">{{t('settings.backStep')}}<ChoiceMenu test-id="back-step" :model-value="String(seekSeconds(backStep))" :options="steps" :label="t('settings.backStep')" @update:model-value="backStep=$event"/></div>
            <div class="pref">{{t('settings.forwardStep')}}<ChoiceMenu test-id="forward-step" :model-value="String(seekSeconds(forwardStep))" :options="steps" :label="t('settings.forwardStep')" @update:model-value="forwardStep=$event"/></div>
            <div class="pref">
              <button class="pref-link" data-testid="edit-shortcuts" :aria-expanded="shortcutsOpen" @click="shortcutsOpen=!shortcutsOpen">{{t('settings.keys')}}<ChevronRight/></button>
              <button v-if="shortcutsOpen && edited" data-testid="reset-shortcuts" @click="resetShortcuts">{{t('settings.resetKeys')}}</button>
            </div>
            <template v-if="shortcutsOpen">
              <div v-for="command in commands" :key="command" class="pref">
                <span>{{t(command)}}<small v-if="recording===command && conflict" role="status" data-testid="shortcut-conflict">{{t('settings.keyConflict',{action:t(conflict)})}}</small></span>
                <button :data-testid="'shortcut-'+command" :aria-label="t(command)+' · '+shortcuts[command]" :aria-pressed="recording===command" @click="recording=command;conflict=undefined" @blur="recording=undefined" @keydown="captureShortcut($event,command)">{{recording===command?t('settings.recordKey'):shortcuts[command]}}</button>
              </div>
            </template>
          </template>
          <template v-else-if="section==='av'">
            <small>{{t('audio')}}</small>
            <div class="pref">{{t('preferredAudio')}}<ChoiceMenu v-model="audio" test-id="default-audio" :options="audioOptions" :label="t('preferredAudio')"/></div>
            <div class="pref">{{t('outputDevice')}}<ChoiceMenu :model-value="availableOutput(device,devices)" test-id="default-device" :options="deviceOptions" :label="t('outputDevice')" @update:model-value="device=$event"/></div>
            <div v-if="endpoint.startsWith('wasapi/')" class="pref">
              <span>{{t('outputMode')}}<small v-if="output.mode==='bitstream'">{{t('bitstreamHint')}}</small></span>
              <span v-if="output.processing">{{t('effectsPcm')}}</span>
              <ChoiceMenu v-else :model-value="output.mode" test-id="default-mode" :options="modeChoices(t)" :label="t('outputMode')" @update:model-value="saveOutput('mode',$event)"/>
            </div>
            <div class="pref">{{t('channelMode')}}<ChoiceMenu :model-value="output.channels" test-id="default-channels" :options="channelChoices(t)" :label="t('channelMode')" @update:model-value="saveOutput('channels',$event)"/></div>
            <label class="pref auth-choice"><span>{{t('nightMode')}}<small>{{t('nightModeHelp')}}</small></span><input :checked="output.night" type="checkbox" role="switch" data-testid="default-night" @change="saveOutput('nightMode',String(!output.night))"/></label>
            <EqualizerSettings :bands="output.eq" :gain="output.replayGain" @save="saveOutput"/>
            <small>{{t('picture')}}</small>
            <div class="pref">{{t('decode')}}<ChoiceMenu v-model="decoder" test-id="default-decoder" :label="t('decode')" :options="[{value:'auto',label:t('transferAuto')},{value:'compatible',label:t('compatibleDecode')},{value:'software',label:t('soft')}]"/></div>
            <div class="pref">{{t('hdrMode')}}<ChoiceMenu :model-value="sdr?'sdr':'auto'" test-id="default-hdr" :options="[{value:'auto',label:t('followDisplay')},{value:'sdr',label:t('mapSdr')}]" label="HDR" @update:model-value="sdr=$event==='sdr'"/></div>
            <div class="pref">{{t('pictureProcessing')}}
              <button class="pref-link" data-testid="processing" :aria-expanded="processingOpen" @click="processingOpen=!processingOpen">
                {{processing.filter(item=>item.enabled).map(item=>t(item.label)).join(' · ')||t('off')}}<ChevronRight/>
              </button>
            </div>
            <template v-if="processingOpen">
              <label v-for="item in processing" :key="item.id" class="pref auth-choice">
                {{t(item.label)}}<input v-model="item.enabled" type="checkbox" role="switch" :data-testid="item.id"/>
              </label>
              <ShaderSettings/>
            </template>
            <label class="pref auth-choice"><span>{{t('matchRefresh')}}<small>{{t('refreshHint')}}</small></span><input v-model="matchRefresh" type="checkbox" role="switch" data-testid="match-refresh"/></label>
            <label class="pref auth-choice">{{t('dimDisplays')}}<input v-model="dimDisplays" type="checkbox" role="switch" data-testid="dim-displays"/></label>
            <div class="pref">{{t('colorSettings')}}
              <button class="pref-link" data-testid="settings-colors" :aria-expanded="colorsOpen" @click="colorsOpen=!colorsOpen">
                {{colors.map(color=>t(color.key)).join(' · ')}}<ChevronRight/>
              </button>
            </div>
            <template v-if="colorsOpen">
              <label v-for="color in colors" :key="color.key" class="pref">{{t(color.key)}}<span class="row"><input v-model="color.value" type="range" min="-100" max="100" :data-testid="'settings-'+color.key"/><output>{{color.value}}</output></span></label>
              <button v-if="colors.some(color=>Number(color.value))" data-testid="settings-reset-colors" @click="colors.forEach(color=>color.value='0')">{{t('resetPicture')}}</button>
            </template>
          </template>
          <template v-else-if="section==='subs'">
            <label class="pref auth-choice">{{t('softHdrSubs')}}<input v-model="softSubtitles" type="checkbox" role="switch" data-testid="hdr-subtitles"/></label>
            <small>{{t('preferredSub')}}</small>
            <div class="pref">{{t('language')}}<ChoiceMenu :model-value="sub||searchLanguage(null,locale)" test-id="default-sub" :options="subOptions" :label="t('preferredSub')" @update:model-value="sub=$event"/></div>
            <label v-if="scope==='online' && sub!=='off'" class="pref auth-choice">
              <span>{{t('autoSubs')}}<small>{{t('autoSubsNotice')}}</small></span>
              <input v-model="autoSubs" type="checkbox" role="switch" data-testid="auto-subs"/>
            </label>
            <small>{{t('settings.localGroup')}}</small>
            <div class="pref folder-pref">
              <Folder/><div class="spacer cut">{{t('folderSub')}}<small class="cut" :title="directory">{{directory}}</small></div>
              <button data-testid="subtitle-folder" @click="chooseFolder">{{t(directory?'switchFolder':'settings.browse')}}</button>
              <button v-if="directory" :aria-label="t('settings.removeFolder')" data-testid="forget-folder" @click="removeFolder"><Trash2/></button>
            </div>
            <small v-if="pickError" role="alert">{{t('error.storage')}}</small>
            <div v-if="directory" class="pref"><span>{{t('settings.scope')}}<small>{{t('settings.privacy')}}</small></span><ChoiceMenu v-model="scope" test-id="subtitle-scope" :options="[{value:'local',label:t('settings.local')},{value:'online',label:t('settings.online')}]" :label="t('settings.scope')"/></div>
            <small>{{t('settings.display')}}</small>
            <div class="pref">{{t('subPreset')}}<ChoiceMenu v-model="preset" test-id="default-preset" :options="presets" :label="t('subPreset')"/></div>
            <label class="pref">{{t('scale')}}<span class="row"><input v-model="scale" type="range" min=".5" max="2.5" step=".1"/><output>{{Number(scale).toFixed(1)}}×</output></span></label>
            <CaptionSettings v-if="preset==='custom'" :scale="Number(scale)" @reset="preset='standard';scale='1'"/>
            <div v-else class="sample" :class="preset" :style="{fontSize:20*Number(scale)+'px'}">{{t('settings.preview')}}</div>
          </template>
          <div v-else id="update-panel"></div>
        </div>
      </div>
    </div>
  </section>
</template>

<style>
.preferences { position: fixed; inset: 0; z-index: 10; display: grid; grid-template-columns: clamp(200px,22vw,260px) 1fr; background: #17171b; --pad: clamp(30px,6vw,86px) }
.preferences aside { display: flex; flex-direction: column; padding: 16px; background: #202025; border-right: 1px solid var(--line); overflow: auto }
.preferences aside button { background: transparent; justify-content: flex-start; border-radius: 11px; padding: 11px 17px; gap: 15px; color: #d4d4da }
.preferences aside button:hover { background: #ffffff0b }
.preferences aside header { font-size: 21px }
.preferences aside header button { padding: 10px }
.preferences aside svg,.preferences .pref svg:not(.choice-trigger svg) { width: 18px; height: 18px; flex: none }
.preferences nav { display: grid; gap: 5px; margin: 34px 0 }
.preferences nav button:last-child { margin-top: 22px; position: relative }
.preferences nav button:last-child::before { content:''; position:absolute; top:-14px; inset-inline:14px; border-top:1px solid var(--line) }
.preferences nav [aria-current] { color: var(--accent) }
.preferences nav:not(:has(button:hover)) [aria-current],.preferences nav [aria-current]:hover { background: #373338 }
.preferences footer { margin: auto 9px 8px; font-weight: 600 }
.preferences small { display: block; font-size: 13px; color: var(--muted); margin-top: 4px; font-weight: 400 }
.settings-content { min-width: 0; min-height: 0; display: flex; flex-direction: column }
.settings-content>header { display: flex; justify-content: flex-end; padding: 8px 16px }
.settings-heading,.settings-inner { width: min(calc(100% - 2 * var(--pad)),780px); margin-inline: auto }
.settings-heading { padding-bottom: 12px }
.settings-heading h1 { font-size: 26px }
.settings-heading .add-source { font-size: 14px; border-radius: 18px; padding: 7px 14px; gap: 6px }
.settings-scroll { overflow-y: auto; scrollbar-gutter: stable both-edges; margin-inline: -8px; padding-bottom: 40px }
.settings-inner>small { margin: 20px 0 5px }
.settings-inner>.pref+small { margin-top: 32px }
.preferences .pref { display: flex; align-items: center; justify-content: space-between; gap: 14px; min-height: 60px; padding: 4px 0 }
.preferences .pref+.pref { border-top: 1px solid var(--line) }
.preferences .pref>span { padding-block: 8px }
.preferences .pref input { flex: none }
.preferences .pref.auth-choice { cursor: pointer }
.preferences .pref output { width: 44px; font-variant-numeric: tabular-nums; text-align: end; color: var(--muted) }
.settings-inner button:not(.choice-trigger) { border-radius: 20px; padding: 8px 15px; font-size: 14px }
.preferences .pref .pref-link { background: transparent; color: #bdbcc5; padding: 8px; gap: 6px }
.preferences .pref .pref-link:hover { background: #ffffff10 }
.preferences .pref .pref-link[aria-expanded=true] svg { rotate: 90deg }
.source-group { margin-top: 18px }
.source-group+.source-group { margin-top: 28px }
.source-group h2 { margin: 0 4px 9px; font-size: 14px; font-weight: 500 }
.source-group h2 span { margin-left: 5px; color: var(--muted); font-size: 12px }
.source-card { background: #212126; box-shadow: var(--rim); border-radius: 15px }
.source-card+.source-card { margin-top: 9px }
.source-card button.source-link { width: 100%; gap: 13px; padding: 15px 18px; text-align: start; background: transparent; border-radius: 15px }
.source-card button.source-link:hover { background: #ffffff08 }
.source-link strong { font-size: 15px; font-weight: 550 }
.source-link .source-kind { padding: 10px; color: var(--accent); background: var(--tint); border-radius: 10px }
.source-link>svg:last-child { color: var(--muted); width: 16px; transition: rotate .2s var(--ease) }
.source-link[aria-expanded=true]>svg:last-child { rotate: 90deg }
.source-current { color: var(--accent); font-size: 12px }
.source-options { margin: 0 18px; border-top: 1px solid var(--line); animation: step-in .18s var(--ease) }
.source-actions { padding-block: 12px }
.source-options label+.source-actions { border-top: 1px solid var(--line) }
.source-actions button.danger { margin-left: auto; background: transparent; gap: 6px; padding-inline: 9px }
.source-actions button.danger:hover { background: #ff9f9914 }
.source-actions svg { width: 16px; height: 16px }
.preferences .choice-trigger { color: #cac9d0; max-width: 58% }
.preferences .sample { margin-top: 12px; background: #0c0c0f; border-radius: 13px; font-weight: 600; padding: 24px; text-align: center }
.sample.warm { color: #ffe2a6 }
.sample.serif { font-family: Georgia, 'SimSun', serif }
.sample.contrast { font-weight: 700; -webkit-text-stroke: 3px black; paint-order: stroke fill }
@media (prefers-reduced-motion: no-preference) {
  .settings-inner { animation: step-in .2s var(--ease) }
  .prefs-enter-active,.prefs-leave-active { transition: opacity .17s var(--ease),transform .22s var(--ease) }
  .prefs-enter-from,.prefs-leave-to { opacity: 0; transform: translateX(10px) }
}
</style>
