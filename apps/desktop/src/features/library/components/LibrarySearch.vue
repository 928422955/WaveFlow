<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import { useI18n } from 'vue-i18n'
import { ArrowLeft, ChevronRight, Search, X } from 'lucide-vue-next'
import Artwork from './Artwork.vue'
import { episodeMask, hideSpoilers } from '@/shared/media/spoilers'
import { clock, requestGate, type SavedTitle, type SearchHit, type Source } from '@/shared/media/domain'
import { fileKey, groupMovies, isSeparated, movieProgress, separateMovie, type MovieGroup } from '../model/movieGroups'

const props=defineProps<{sources:Source[],saved:SavedTitle[]}>()
const emit=defineEmits<{pick:[hit:SearchHit,version?:string]}>()
const {t}=useI18n()
const dialog=ref<HTMLDialogElement>()
const visible=ref(false)
const input=ref<HTMLInputElement>()
const searchText=ref('')
const query=computed({
  get:()=>searchText.value,
  set:(term:string)=>search(term,140)
})
const results=ref<SearchHit[]>([])
const groups=computed(()=>groupMovies(results.value))
const progress=computed(()=>movieProgress(props.saved))
const expanded=shallowRef<MovieGroup>()
let parentIndex=0
let parentScroll=0
const list=ref<HTMLElement>()
const selected=ref(0)
const pending=ref(false)
const failed=ref(false)
const next=requestGate()
const names=computed(()=>new Map(props.sources.map(source=>[source.id,source.name])))
let timer:number|undefined

/** 只在明确选定文件后沿用该文件的版本，不在不同来源之间复制断点。 */
function resume(hit:SearchHit) {
  return props.saved.find(title=>title.id===hit.id && title.key===hit.item.key && !title.pinned && title.position>0)
}

const rows=computed(()=>{
  const entries=expanded.value?[expanded.value]:groups.value
  return entries.flatMap(group=>{
    const split=isSeparated(group)
    const bundled=!expanded.value && !split && group.copies.length>1
    const copies=bundled?group.copies.slice(0,1):group.copies
    return copies.map(hit=>{
      const saved=!bundled && group.copies.length>1?resume(hit):undefined
      const source=names.value.get(hit.id)??''
      const label=bundled?t('copyCount',{count:group.copies.length}):source
      const details=[label,hit.item.detail,saved?clock(saved.position):''].filter(Boolean).join(' · ')
      const filename=hit.item.key.split(/[\\/]/).at(-1)
      const title=expanded.value && !/^(video|dlna):/.test(hit.item.key)?filename:hit.item.name
      const mask=hideSpoilers.value?episodeMask(hit.item,progress.value.get(fileKey(hit.id,hit.item.key)),
        {series:hit.series??undefined}):undefined
      return {hit,group,bundled,split,details,title:mask?.name??title,art:mask?.art??hit.item,version:saved?.version}
    })
  })
})
const current=computed(()=>rows.value[selected.value])

/** 直接查询片库页带来的关键词，等输入框更新后再全选。 */
async function show(initial='') {
  visible.value=true
  search(initial,0)
  await nextTick()
  dialog.value?.showModal()
  input.value?.focus()
  input.value?.select()
}

/** 原生 close 可能晚于下一次快捷键重开，不能让旧事件清空新查询。 */
function onClosed(event:Event) {
  if (event.target!==dialog.value || dialog.value?.open) {
    return
  }
  visible.value=false
  query.value=''
}

/** 快速输入只展示最新请求；退出时使已在执行的本地查询失效。 */
function clear() {
  window.clearTimeout(timer)
  next()
  results.value=[]
  expanded.value=undefined
  parentScroll=0
  parentIndex=0
  if (list.value) {
    list.value.scrollTop=0
  }
  pending.value=false
  failed.value=false
  selected.value=0
}

/** 只对连续输入防抖；清空或关闭时丢弃尚未返回的旧结果。 */
function search(term:string,delay:number) {
  clear()
  searchText.value=term
  if (!term.trim()) {
    return
  }
  const current=next()
  pending.value=true
  timer=window.setTimeout(async()=>{
    try {
      const hits=await invoke<SearchHit[]>('search_titles',{term})
      if (current()) {
        results.value=hits
      }
    } catch {
      if (current()) {
        failed.value=true
      }
    } finally {
      if (current()) {
        pending.value=false
      }
    }
  },delay)
}

/** 方向键移动预选项，不抢走文本输入焦点。 */
async function move(offset:number) {
  selected.value=Math.max(0,Math.min(rows.value.length-1,selected.value+offset))
  await nextTick()
  dialog.value?.querySelector('[aria-selected=true]')?.scrollIntoView({block:'nearest'})
}

/** 退出来源选择时恢复搜索位置，第二次返回才关闭整个面板。 */
async function back() {
  if (!expanded.value) {
    dialog.value?.close()
    return
  }
  expanded.value=undefined
  selected.value=parentIndex
  await nextTick()
  if (list.value) {
    list.value.scrollTop=parentScroll
  }
  input.value?.focus({preventScroll:true})
}

/** 一个作品对应多个文件时先展示来源，绝不默认唤醒第一台服务器。 */
async function choose(index:number) {
  const row=rows.value[index]
  if (!row) {
    return
  }
  if (!row.bundled) {
    dialog.value?.close()
    emit('pick',row.hit,row.version)
    return
  }
  parentIndex=index
  parentScroll=list.value?.scrollTop??0
  expanded.value=row.group
  selected.value=0
  await nextTick()
  if (list.value) {
    list.value.scrollTop=0
  }
  input.value?.focus({preventScroll:true})
}

/** 只切换当前作品的显示方式，收藏、观看进度和原始索引保持原样。 */
async function separate(group:MovieGroup,split:boolean) {
  separateMovie(group,split)
  expanded.value=undefined
  selected.value=Math.max(0,rows.value.findIndex(row=>row.group===group))
  await move(0)
  input.value?.focus({preventScroll:true})
}

defineExpose({show})
onBeforeUnmount(clear)
</script>

<template>
  <dialog v-if="visible" class="finder" ref="dialog" :aria-label="t('findAll')" @keydown.esc.prevent="back" @close="onClosed">
    <div class="row">
      <button v-if="expanded" data-testid="find-back" :aria-label="t('goBack')" @click="back"><ArrowLeft/></button>
      <Search v-else/>
      <input type="search" data-testid="find-term" v-model="query" ref="input" maxlength="128" :placeholder="t('findAll')" :aria-label="t('findAll')" role="combobox"
        :aria-expanded="!!rows.length" aria-controls="find-hits" :aria-activedescendant="rows.length?'hit-'+selected:undefined"
        @keydown.down.prevent="move(1)" @keydown.up.prevent="move(-1)" @keydown.enter.prevent="!$event.isComposing && choose(selected)"/>
      <button :aria-label="t('close')" @click="dialog?.close()"><X/></button>
    </div>
    <div class="row result-scope">
      <small role="status" class="spacer cut">{{expanded?t('chooseCopy'):t(failed?'error.storage':pending?'loading':query.trim() && !rows.length?'noItems':'findScope')}}</small>
      <button v-if="expanded" data-testid="split-film" @click="separate(expanded,true)">{{t('splitFilm')}}</button>
      <button v-else-if="current?.split" data-testid="merge-film" @click="separate(current.group,false)">{{t('mergeFilm')}}</button>
    </div>
    <div id="find-hits" ref="list" role="listbox" :aria-label="t(expanded?'chooseCopy':'findAll')">
      <button v-for="({hit,bundled,title,details,art},index) in rows" :id="'hit-'+index" :key="JSON.stringify([hit.id,hit.item.key])" data-testid="find-hit"
        role="option" :aria-selected="selected===index" @pointermove="selected=index" @click="choose(index)">
        <span class="cover"><Artwork :key="art.key" :id="hit.id" :item="art" wide/></span>
        <span class="cut spacer">{{title}}<small>{{details}}</small></span>
        <ChevronRight v-if="bundled"/>
      </button>
    </div>
  </dialog>
</template>

<style scoped>
.finder { width: min(640px,80vw); padding: 18px }
.finder input { flex: 1; background: transparent; border: none; padding: 9px; font-size: 18px }
.result-scope { min-height: 34px; margin: 4px 0 }
.result-scope button { background: transparent; color: var(--accent); font-size: 13px; padding: 5px 8px }
[role=listbox] { max-height: 58vh; overflow-y: auto }
[role=option] { width: 100%; text-align: left; justify-content: start; gap: 16px; background: transparent; transition-property: color,scale }
[role=option]:hover:not([aria-selected=true]) { background: transparent }
[aria-selected=true] { background: var(--tint); color: var(--accent) }
.cover { width: 92px; flex: none; margin: 0; border-radius: 7px }
.cut small { display: block; margin-top: 4px }
</style>
