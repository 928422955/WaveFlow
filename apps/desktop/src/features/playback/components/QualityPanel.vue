<script setup lang="ts">
import { computed, toRefs } from 'vue'
import { useI18n } from 'vue-i18n'
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import { profileId, qualityGroups, qualityName, qualityRate, resolutionLabel, type Quality, type QualityStatus } from '../model/autoQuality'
import { qualityLabel, type Snapshot, type Version } from '@/shared/media/domain'

const props=defineProps<{
  automaticQuality:boolean
  rendition?:Quality
  renditions:Quality[]
  versions:Version[]
  version?:string
  state?:Snapshot
  qualityStatus:QualityStatus
}>()
const emit=defineEmits<{choose:[id:string];version:[id:string];opened:[open:boolean]}>()
const {t}=useI18n()
const {automaticQuality,rendition,renditions,versions,state}=toRefs(props)
const qualityChoices=computed(()=>{
  const current=rendition.value
  return current && !renditions.value.some(entry=>profileId(entry)===profileId(current))
    ?[current,...renditions.value]:renditions.value
})
const qualityGroupsList=computed(()=>qualityGroups(qualityChoices.value))
const activeQualityGroup=computed(()=>{
  const current=rendition.value
  if (!current) {
    return undefined
  }
  return qualityGroupsList.value.find(group=>group.label===qualityName(current))
})
const resolutionValue=computed(()=>{
  if (automaticQuality.value) {
    return 'auto'
  }
  if (!rendition.value) {
    return 'direct'
  }
  return activeQualityGroup.value?.label??'direct'
})
const bitrateValue=computed(()=>{
  if (automaticQuality.value) {
    return 'auto'
  }
  return rendition.value?String(rendition.value.bitrate):'direct'
})
const originalQuality=computed(()=>{
  const original=versions.value.find(entry=>entry.active)
  const rate=original?.bitrate
  return [resolutionLabel(original),rate && rate>0?Number((rate/1000000).toFixed(1))+' Mbps':''].filter(Boolean).join(' · ')
})
/** 分辨率选择器只列原画、聚合后的分辨率档和自动，码率折叠到独立选择器。 */
const resolutionOptions=computed(()=>{
  const options=[{value:'direct',label:t('directQuality'),detail:originalQuality.value}]
  for (const group of qualityGroupsList.value) {
    options.push({value:group.label,label:group.label,detail:''})
  }
  options.push({value:'auto',label:t('autoQuality'),detail:''})
  return options
})
/** 码率选择器跟随当前分辨率；原画与自动模式仅展示不可切换的状态。 */
const bitrateOptions=computed(()=>{
  if (automaticQuality.value) {
    return [{value:'auto',label:t('autoQuality'),detail:''}]
  }
  if (!rendition.value) {
    const original=versions.value.find(entry=>entry.active)
    const rate=original?.bitrate
    const label=rate && rate>0?Number((rate/1000000).toFixed(1))+' Mbps':t('directQuality')
    return [{value:'direct',label,detail:''}]
  }
  const group=activeQualityGroup.value
  if (!group) {
    return [{value:String(rendition.value.bitrate),label:qualityRate(rendition.value,qualityChoices.value),detail:''}]
  }
  return group.entries.map(entry=>({value:String(entry.bitrate),label:qualityRate(entry,qualityChoices.value),detail:''}))
})
const currentQuality=computed(()=>{
  if (rendition.value) {
    return [qualityLabel(undefined,state.value),qualityRate(rendition.value,qualityChoices.value)].filter(Boolean).join(' · ')
  }
  return qualityLabel(versions.value.find(entry=>entry.active),state.value)
})
const versionLabel=computed(()=>t(props.version?.startsWith('mpls:')?'discPlaylists':'version'))
const versionOptions=computed(()=>versions.value.map(entry=>{
  const quality=qualityLabel(entry)
  return {value:entry.id,label:quality?quality+'  ·  '+entry.title.replace(/ · \d+p$/,''):entry.title}
}))

/** 切换分辨率时优先沿用同码率档，没有对应档位就取该分辨率的最高码率。 */
function chooseResolution(value:string) {
  if (value==='direct' || value==='auto') {
    emit('choose',value)
    return
  }
  const group=qualityGroupsList.value.find(entry=>entry.label===value)
  if (!group) {
    return
  }
  const current=rendition.value
  const target=current?group.entries.find(entry=>entry.bitrate===current.bitrate)??group.entries[0]:group.entries[0]
  if (target) {
    emit('choose',profileId(target))
  }
}

/** 只在当前分辨率组内切换码率档位。 */
function chooseBitrate(value:string) {
  const target=activeQualityGroup.value?.entries.find(entry=>String(entry.bitrate)===value)
  if (target) {
    emit('choose',profileId(target))
  }
}
</script>

<template>
  <div class="quality" :aria-busy="qualityStatus==='loading' || qualityStatus==='switching'">
    <template v-if="renditions.length || rendition">
      <ChoiceMenu test-id="quality" :options="resolutionOptions"
        :model-value="resolutionValue" :label="t('resolution')" :disabled="qualityStatus==='switching'"
        @update:model-value="chooseResolution" @opened="emit('opened',$event)">
        <span class="spacer">{{t(qualityStatus==='switching'?'notice.switching':'resolution')}}</span>
      </ChoiceMenu>
      <ChoiceMenu test-id="quality-bitrate" :options="bitrateOptions"
        :model-value="bitrateValue" :label="t('bitrate')"
        :disabled="qualityStatus==='switching' || automaticQuality || !rendition"
        @update:model-value="chooseBitrate" @opened="emit('opened',$event)">
        <span class="spacer">{{t('bitrate')}}</span>
      </ChoiceMenu>
    </template>
    <div v-else class="row direct-quality" data-testid="direct-quality" :data-state="qualityStatus" :data-tip="qualityStatus==='unavailable'?t('qualityUnavailable'):undefined">
      <span class="spacer">{{t('quality')}}</span>
      <span v-if="qualityStatus==='loading'" class="loading-quality" :aria-label="t('loading')"></span>
      <span v-else>{{t('directQuality')}}</span>
    </div>
    <small class="quality-current cut" data-testid="quality-current" :title="currentQuality">{{currentQuality}}</small>
    <small v-if="qualityStatus==='denied'" role="status" data-testid="quality-denied">{{t('qualityDenied')}}</small>
    <small v-if="qualityStatus==='incompatible'" role="status" data-testid="quality-incompatible">{{t('qualityIncompatible')}}</small>
    <small v-if="qualityStatus==='rejected'" role="status" data-testid="quality-rejected">{{t('qualityRejected')}}</small>
    <ChoiceMenu v-if="versions.length>1" test-id="versions" :options="versionOptions" :model-value="version" :label="versionLabel" @update:model-value="emit('version',$event)" @opened="emit('opened',$event)">
      <span class="spacer">{{versionLabel}}</span>
    </ChoiceMenu>
  </div>
</template>

<style scoped>
.direct-quality { box-sizing: border-box }
.quality { margin-bottom: 5px; padding-bottom: 6px; border-bottom: 1px solid var(--line) }
.quality :deep(.choice-trigger + .choice-trigger) { margin-top: 2px }
.quality :deep(.choice-trigger .cut),.direct-quality span:last-child { color: var(--accent); font-weight: 600 }
.quality :deep(.choice-trigger:disabled) { opacity: .55 }
.quality small { display: block; margin: 5px 10px 0; color: var(--muted); line-height: 1.45 }
.quality .quality-current { margin-top: 4px; font-size: 12px; font-variant-numeric: tabular-nums }
.loading-quality { width: 52px; height: 12px; border-radius: 6px; background: #ffffff24 }
@media (prefers-reduced-motion: no-preference) {
  .loading-quality { animation: quality-load .7s ease-in-out infinite alternate }
}
@keyframes quality-load { to { opacity: .35 } }
</style>
