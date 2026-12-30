<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { Captions, ChevronDown, FileVideo, Video, Volume2 } from 'lucide-vue-next'
import { languageName, type Version } from '@/shared/media/domain'
import { byteSize, streamRate } from '@/shared/media/playbackStats'

const props=defineProps<{version?:Version,studios:string[],premiered?:string}>()
const {t,locale}=useI18n()
const names=computed(()=>new Intl.DisplayNames([locale.value],{type:'language'}))
const info=computed(()=>props.version?.info)
const file=computed(()=>[
  info.value?.container,
  props.version?.size && byteSize(props.version.size),
  info.value?.added && t('addedDate')+' '+info.value.added
].filter(Boolean).join(' · '))
const video=computed(()=>{
  const source=props.version
  const stream=info.value
  if (!source) {
    return ''
  }
  return [source.width && source.height && source.width+' × '+source.height,source.codec,
    stream?.range,stream?.bitDepth && stream.bitDepth+' bit',
    stream?.fps && Number(stream.fps.toFixed(3))+' fps',streamRate(source.bitrate??null)].filter(Boolean).join(' · ')
})

/** 仅翻译明确的语言代码，保留服务端提供的音轨名称和技术参数。 */
function trackName(title:string) {
  return title.replace(/^[a-z]{2,3}(?= · )/,code=>languageName(code,names.value)||code)
}

const rows=computed(()=>[
  {key:'video',icon:Video,values:video.value?[video.value]:[]},
  {key:'audio',icon:Volume2,values:info.value?.audio.map(trackName)??[]},
  {key:'subtitle',icon:Captions,values:info.value?.subtitles.map(trackName)??[]}
].filter(row=>row.values.length))
</script>

<template>
  <section v-if="rows.length || studios.length || premiered || file || info?.filename" class="media-info" data-testid="media-info">
    <h2>{{t('mediaInfo')}}</h2>
    <div v-if="studios.length || premiered" class="row production">
      <span v-if="studios.length" data-testid="studios"><small>{{t('studios')}}</small>{{studios.join(' · ')}}</span>
      <span v-if="premiered"><small>{{t('premiered')}}</small>{{premiered}}</span>
    </div>
    <div v-if="file || info?.filename" class="file">
      <small class="row"><FileVideo/>{{t('fileInfo')}}</small>
      <span v-if="info?.filename">{{info.filename}}</span>
      <small v-if="file">{{file}}</small>
    </div>
    <div v-if="rows.length" class="streams">
      <div v-for="row in rows" :key="row.key" :data-testid="'info-'+row.key">
        <small class="row"><component :is="row.icon"/>{{t(row.key)}}</small>
        <span>{{row.values[0]}}</span>
        <details v-if="row.values.length>1">
          <summary>{{t('moreTracks')}} ({{row.values.length}})<ChevronDown/></summary>
          <span v-for="(value,index) in row.values.slice(1)" :key="index">{{value}}</span>
        </details>
      </div>
    </div>
  </section>
</template>

<style scoped>
.media-info { margin: 30px var(--gutter) 0; display: grid; gap: 10px; font-size: 14px; line-height: 1.6; overflow-wrap: anywhere }
h2 { font-size: 19px; font-weight: 600 }
.production { flex-wrap: wrap; gap: 4px 24px; margin-bottom: 4px }
.production small { margin-right: 10px }
.file,.streams { padding: 14px 18px; background: #ffffff09; border-radius: 12px; display: grid; gap: 4px }
.streams { grid-template-columns: repeat(auto-fit,minmax(min(100%,210px),1fr)); gap: 16px }
.streams small { margin-bottom: 4px }
span { display: block; user-select: text }
small.row,summary { gap: 6px }
svg { width: 15px; height: 15px }
summary { cursor: pointer; display: inline-flex; align-items: center; padding-block: 4px; font-size: 13px; color: var(--accent) }
details[open] svg { rotate: 180deg }
</style>
