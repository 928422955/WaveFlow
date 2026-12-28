<script lang="ts">
import { invoke } from '@tauri-apps/api/core'
import { computed, inject, onBeforeUnmount, onMounted, ref, watch, type Ref } from 'vue'
import type { Card } from './domain'
import { artChoice, artUnavailable } from './customArt'

const pending:Array<()=>void>=[]
let running=0
const depths=new Map<string,Promise<number>>()
const cache=new Map<string,Blob>()
const requests=new Map<string,Promise<Blob>>()
let cacheBytes=0
const targets=new WeakMap<Element,Ref<boolean>>()
const visibility=new IntersectionObserver(entries=>{
  for (const entry of entries) {
    const shown=targets.get(entry.target)
    if (shown) {
      shown.value=entry.isIntersecting
    }
  }
},{rootMargin:'140px'})

/** 复用在途请求，命中的海报移至缓存末端，优先淘汰长期未访问的图片。 */
function cachedImage(token:string) {
  const blob=cache.get(token)
  if (!blob) {
    return requests.get(token)
  }
  cache.delete(token)
  cache.set(token,blob)
  return blob
}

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

/** 海报队列限制并发数，避免滚动时抢占视频网络带宽。 */
async function loadImage(id:string,key:string,wide:boolean,tag:string,cachedOnly:boolean,current:()=>boolean,custom=false) {
  const token=JSON.stringify([id,key,wide,tag])
  const existing=custom?undefined:cachedImage(token)
  if (existing) {
    return existing
  }
  if (running>=4) {
    await new Promise<void>(resolve=>pending.push(resolve))
  }
  running++
  try {
    if (!current()) {
      return
    }
    if (custom) {
      const bytes=await invoke<ArrayBuffer>('custom_art',{id,key,wide})
      return new Blob([bytes])
    }
    const saved=cachedImage(token)
    if (saved) {
      return saved
    }
    const task=invoke<ArrayBuffer>('artwork',{id,key,wide,tag,cachedOnly}).then(bytes=>new Blob([bytes]))
    requests.set(token,task)
    const blob=await task.finally(()=>requests.delete(token))
    while (cacheBytes+blob.size>32*1024*1024 && cache.size) {
      const oldest=cache.keys().next().value!
      cacheBytes-=cache.get(oldest)!.size
      cache.delete(oldest)
    }
    if (!cache.has(token)) {
      cacheBytes+=blob.size
      cache.set(token,blob)
    }
    return blob
  } finally {
    running--
    pending.shift()?.()
  }
}
</script>

<script setup lang="ts">
const props=defineProps<{item:Card,id:string,wide?:boolean,poster?:boolean}>()
const offlineSources=inject<Ref<Set<string>>>('offlineSources')
const disconnected=computed(()=>offlineSources?.value.has(props.id)??false)
const element=ref<HTMLElement>()
const image=ref('')
const choice=computed(()=>{
  const selected=artChoice(props.id,props.item,!!props.wide)
  return selected?.missing?undefined:selected
})
const visible=ref(false)
const discovered=ref(1)
const knownParts=computed(()=>props.item.parts??props.item.feature?.parts)
const layers=computed(()=>props.poster?Math.min(3,knownParts.value??discovered.value)-1:0)
let revision=0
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
  revision++
  if (image.value) {
    URL.revokeObjectURL(image.value)
    image.value=''
  }
}

/** 每次只请求一张当前可见图片，缺少剧照时回退到同片海报。 */
async function refresh() {
  clear()
  if (!visible.value) {
    return
  }
  const feature=props.item.feature
  const wide=Boolean(props.wide && feature?.backdrop)
  const tag=feature?.tags[wide?1:0]
  const custom=choice.value
  if (!tag && !custom) {
    return
  }
  const generation=revision
  try {
    const blob=await loadImage(props.id,custom?.key??props.item.artKey??props.item.key,custom?.wide??wide,tag??'',disconnected.value,()=>generation===revision,!!custom)
    if (generation===revision && blob) {
      image.value=URL.createObjectURL(blob)
    }
  } catch {
    if (generation===revision) {
      if (custom) {
        artUnavailable(custom)
      }
      clear()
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
  clear()
}

watch([()=>props.item.key,()=>props.item.artKey,()=>props.item.feature?.tags.join('|'),()=>props.id,()=>props.wide,visible,disconnected,choice],refresh)
onMounted(()=>{
  targets.set(element.value!,visible)
  visibility.observe(element.value!)
})
onBeforeUnmount(()=>{
  if (element.value) {
    visibility.unobserve(element.value)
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
  <span ref="element" class="artwork" :class="{landscape:wide}" :style="{'--hue':design.hue}" aria-hidden="true">
    <span v-if="!image" class="contour" :data-theme="design.variant"></span>
    <span v-if="!image && !wide" class="poster-name">{{item.name.replace(/\.[a-z0-9]{2,4}$/i,'')}}</span>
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
