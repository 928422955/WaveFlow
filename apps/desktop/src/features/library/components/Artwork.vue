<script lang="ts">
import { invoke } from '@tauri-apps/api/core'
import { computed, inject, onBeforeUnmount, onMounted, ref, watch, type Ref } from 'vue'
import type { Card } from '@/shared/media/domain'
import { artChoice, artUnavailable } from '../model/customArt'
import { createArtworkLoader } from '../model/artworkLoader'

const loadImage=createArtworkLoader()
const depths=new Map<string,Promise<number>>()
const targets=new WeakMap<Element,{visible:Ref<boolean>;near:Ref<boolean>}>()

/** 视口内图片先加载，边缘预读只占用空闲名额。两个观察器由所有卡片复用。 */
function observeArtwork(field:'visible'|'near',rootMargin:string) {
  return new IntersectionObserver(entries=>{
    for (const entry of entries) {
      const target=targets.get(entry.target)
      if (target) {
        target[field].value=entry.isIntersecting
      }
    }
  },{rootMargin})
}

const visibility=observeArtwork('visible','0px')
const proximity=observeArtwork('near','140px')

/** 同一部剧在多个分区共享查询，失败不缓存，单次会话至多保留 256 项。 */
function seriesDepth(id:string,key:string) {
  const token=JSON.stringify([id,key])
  const existing=depths.get(token)
  if (existing) {
    return existing
  }
  if (depths.size>=256) {
    depths.delete(depths.keys().next().value!)
  }
  const request=invoke<number>('series_depth',{id,key}).catch(()=>{
    depths.delete(token)
    return 1
  })
  depths.set(token,request)
  return request
}

</script>

<script setup lang="ts">
const props=defineProps<{item:Card,id:string,wide?:boolean,poster?:boolean}>()
const offlineSources=inject<Ref<Set<string>>>('offlineSources')
const disconnected=computed(()=>offlineSources?.value.has(props.id)??false)
const element=ref<HTMLElement>()
const image=ref('')
const failed=ref(false)
const landscape=computed(()=>Boolean(props.wide && props.item.feature?.backdrop))
const imageTag=computed(()=>props.item.feature?.tags[landscape.value?1:0])
const choice=computed(()=>{
  const selected=artChoice(props.id,props.item,!!props.wide)
  return selected?.missing?undefined:selected
})
const visible=ref(false)
const near=ref(false)
const eligible=computed(()=>visible.value || near.value)
const fallback=computed(()=>!image.value && (failed.value || !imageTag.value && !choice.value))
const discovered=ref(1)
const knownParts=computed(()=>props.item.parts??props.item.feature?.parts)
const layers=computed(()=>props.poster?Math.min(3,knownParts.value??discovered.value)-1:0)
let request:AbortController|undefined
let displayedKey=''
let displayedToken:string|undefined
const design=computed(()=>{
  const palette=[193,227,167,27,356,253,207,45]
  let hash=0
  for (const char of props.item.name) {
    hash=(hash*31+char.charCodeAt(0))>>>0
  }
  return {hue:palette[hash%palette.length],variant:(hash>>>3)%4}
})

/** 回收已离屏资源，丢弃已过期的图片响应。 */
function clear() {
  request?.abort()
  request=undefined
  displayedToken=undefined
  displayedKey=''
  if (image.value) {
    URL.revokeObjectURL(image.value)
    image.value=''
  }
}

/** 每次只请求一张当前可见图片，缺少剧照时回退到同片海报。 */
async function refresh() {
  request?.abort()
  failed.value=false
  if (!eligible.value) {
    clear()
    return
  }
  const wide=landscape.value
  const tag=imageTag.value
  const custom=choice.value
  if (!tag && !custom) {
    clear()
    return
  }
  const key=custom?.key??props.item.artKey??props.item.key
  const id=props.id
  const cachedOnly=disconnected.value
  const token=custom?undefined:JSON.stringify([id,key,wide,tag])
  const identity=JSON.stringify([id,key,wide,!!custom])
  if (identity!==displayedKey) {
    clear()
  }
  if (image.value && token && displayedToken===token) {
    return
  }
  request=new AbortController()
  const {signal}=request
  try {
    const blob=await loadImage(token,cachedOnly,signal,async()=>{
      const bytes=custom?await invoke<ArrayBuffer>('custom_art',{id,key,wide:custom.wide}):
        await invoke<ArrayBuffer>('artwork',{id,key,wide,tag,cachedOnly})
      return new Blob([bytes])
    },()=>visible.value)
    if (signal.aborted || !blob) {
      return
    }
    const url=URL.createObjectURL(blob)
    if (image.value) {
      const replacement=new Image()
      replacement.src=url
      try {
        await replacement.decode()
      } catch {
        URL.revokeObjectURL(url)
        return
      }
      if (signal.aborted) {
        URL.revokeObjectURL(url)
        return
      }
      URL.revokeObjectURL(image.value)
    }
    displayedKey=identity
    displayedToken=token
    image.value=url
  } catch {
    if (!signal.aborted) {
      if (custom) {
        artUnavailable(custom)
      }
      failed.value=!image.value
    }
  }
}

watch([visible,()=>props.id,()=>props.item.key,()=>props.poster,knownParts,disconnected],([shown,id,key,poster,count],_,cleanup)=>{
  discovered.value=1
  if (disconnected.value || props.item.sourceId || !shown || !poster || count || !key.startsWith('series:')) {
    return
  }
  let active=true
  const timer=window.setTimeout(async()=>{
    const depth=await seriesDepth(id,key)
    if (active) {
      discovered.value=Math.max(1,depth)
    }
  },240)
  cleanup(()=>{
    active=false
    window.clearTimeout(timer)
  })
})

/** 已过期的解码错误不能清除新图；自选图片损坏时重新加载原图。 */
function imageFailed(event:Event) {
  if ((event.target as HTMLImageElement).src!==image.value) {
    return
  }
  if (choice.value) {
    artUnavailable(choice.value)
  }
  failed.value=true
  clear()
}

watch([()=>props.item.key,()=>props.item.artKey,imageTag,()=>props.id,landscape,eligible,disconnected,choice],refresh)
onMounted(()=>{
  targets.set(element.value!,{visible,near})
  visibility.observe(element.value!)
  proximity.observe(element.value!)
})
onBeforeUnmount(()=>{
  if (element.value) {
    visibility.unobserve(element.value)
    proximity.unobserve(element.value)
    targets.delete(element.value)
  }
  clear()
})
</script>

<template>
  <span v-if="layers>0" class="poster-backs" aria-hidden="true" :style="{'--hue':design.hue}">
    <span v-for="layer in layers" :key="layer" class="poster-back">
      <Artwork v-if="item.backs?.[layer-1]" :id="item.backs[layer-1].sourceId??id" :item="item.backs[layer-1]"/>
      <img v-else-if="image" :src="image" alt="" decoding="async"/>
    </span>
  </span>
  <span ref="element" class="artwork" :class="{landscape:wide,fallback}" :style="{'--hue':design.hue}" aria-hidden="true">
    <span v-if="fallback" class="contour" :data-theme="design.variant"></span>
    <span v-if="fallback && !wide" class="poster-name">{{item.name.replace(/\.[a-z0-9]{2,4}$/i,'')}}</span>
    <img v-if="image" :key="image" :src="image" alt="" decoding="async" @error="imageFailed"/>
  </span>
</template>

<style scoped>
.contour[data-theme="1"] { left: 0; top: 12%; width: 90%; height: 80%; background: repeating-radial-gradient(ellipse at center,#ffd69c80 0 1px,transparent 2px 5px); box-shadow: none; mask-image: linear-gradient(100deg,transparent 5%,black 86%) }
.contour[data-theme="2"] { inset: 0; width: auto; height: auto; transform: none; border-radius: 0; background: radial-gradient(circle at 65% 33%,#ffdfa3 0 9%,transparent 9.5%),linear-gradient(162deg,transparent 48%,#17323f90 48.4% 57%,#0a1d29bd 57.3%),linear-gradient(204deg,transparent 52%,#142a39 52.5%) }
.contour[data-theme="3"] { transform: rotate(42deg); top: -25%; left: -41%; background: linear-gradient(45deg,#101b2a,transparent); box-shadow: 0 24px 0 #0c1a2880,0 25px 0 #ffdfbb70,0 64px 0 #14203170,0 65px 0 #fdf7cd80,0 114px 0 #1e263760 }
.landscape .contour[data-theme="1"] { left: 42%; height: 125%; width: 60% }
.landscape .contour[data-theme="3"] { left: 6%; top: -96% }
</style>
