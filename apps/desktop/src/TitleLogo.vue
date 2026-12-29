<script setup lang="ts">
import { invoke } from '@tauri-apps/api/core'
import { onBeforeUnmount, ref, watch } from 'vue'

const props=defineProps<{id:string,itemKey:string,name:string}>()
const cache=new Map<string,string>()
const image=ref('')
let revision=0

/** 同一作品复用已加载的艺术字，避免详情页来回切换时闪烁。 */
function cacheLogo(key:string,url:string) {
  if (cache.size>=24) {
    const oldest=cache.keys().next().value
    if (oldest) {
      URL.revokeObjectURL(cache.get(oldest)!)
      cache.delete(oldest)
    }
  }
  cache.set(key,url)
}

/** 读取后端缓存或远程艺术字；缺失时保留文字标题，不影响详情内容。 */
async function refresh() {
  const key=props.id+'\0'+props.itemKey
  const existing=cache.get(key)
  if (existing) {
    image.value=existing
    return
  }
  image.value=''
  const current=++revision
  try {
    const bytes=await invoke<ArrayBuffer>('title_logo',{id:props.id,key:props.itemKey})
    if (current!==revision) {
      return
    }
    const url=URL.createObjectURL(new Blob([bytes]))
    cacheLogo(key,url)
    image.value=url
  } catch {
    if (current===revision) {
      image.value=''
    }
  }
}

watch(()=>[props.id,props.itemKey],refresh,{immediate:true})
onBeforeUnmount(()=>{ revision++ })
</script>

<template>
  <span class="title-logo-box">
    <img v-if="image" class="title-logo" :src="image" alt="" decoding="async" data-testid="title-logo"/>
    <h1 :title="name" :class="{hidden:!!image}">{{name}}</h1>
  </span>
</template>

<style scoped>
.title-logo-box { display: flex; align-items: center; justify-content: center; height: clamp(72px,9.5cqw,132px); min-width: 0 }
.title-logo { display: block; max-width: 100%; max-height: clamp(72px,9.5cqw,132px); width: auto; height: auto; object-fit: contain; filter: drop-shadow(0 2px 12px #0007); animation: logo-in .2s var(--ease) }
.title-logo-box h1 { display: grid; place-items: center; width: 100%; height: 100%; text-align: center }
h1.hidden { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); white-space: nowrap }
@keyframes logo-in { from { opacity: 0 } }
</style>
