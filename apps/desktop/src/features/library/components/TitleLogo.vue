<script lang="ts">
import { invoke } from '@tauri-apps/api/core'
import { computed, inject, ref, watch, type Ref } from 'vue'
import type { Card } from '@/shared/media/domain'
import { createLogoReader } from '../model/titleLogo'

const logo=createLogoReader((id,key,cachedOnly)=>invoke<ArrayBuffer>('title_logo',{id,key,cachedOnly}))
</script>

<script setup lang="ts">
const props=defineProps<{id:string,item:Card}>()
const offline=inject<Ref<Set<string>>>('offlineSources')
const cachedOnly=computed(()=>offline?.value.has(props.id)??false)
const name=computed(()=>props.item.name)
const image=ref('')

watch(()=>logo(props.item,props.id,cachedOnly.value),async (request,_,cleanup)=>{
  let active=true
  image.value=''
  cleanup(()=>{
    active=false
    if (image.value) {
      URL.revokeObjectURL(image.value)
    }
  })
  const blob=await request
  if (active && blob) {
    image.value=URL.createObjectURL(blob)
  }
},{immediate:true})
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
