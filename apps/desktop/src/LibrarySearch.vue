<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import { useI18n } from 'vue-i18n'
import { Search, X } from 'lucide-vue-next'
import Artwork from './Artwork.vue'
import { requestGate, type SearchHit, type Source } from './domain'

const props=defineProps<{sources:Source[]}>()
const emit=defineEmits<{pick:[hit:SearchHit]}>()
const {t}=useI18n()
const dialog=ref<HTMLDialogElement>()
const input=ref<HTMLInputElement>()
const query=ref('')
const results=ref<SearchHit[]>([])
const selected=ref(0)
const pending=ref(false)
const failed=ref(false)
const next=requestGate()
const names=computed(()=>new Map(props.sources.map(source=>[source.id,source.name])))
let timer:number|undefined

/** 打开系统模态层，焦点留在输入框，关闭后由浏览器还原。 */
function show(initial='') {
  dialog.value?.showModal()
  input.value?.focus()
  query.value=initial
  input.value?.select()
}

/** 快速输入只展示最新请求；退出时使已在执行的本地查询失效。 */
function clear() {
  window.clearTimeout(timer)
  next()
  results.value=[]
  pending.value=false
  failed.value=false
  selected.value=0
}

watch(query,term=>{
  clear()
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
  },140)
})

/** 方向键移动预选项，不抢走文本输入焦点。 */
async function move(offset:number) {
  selected.value=Math.max(0,Math.min(results.value.length-1,selected.value+offset))
  await nextTick()
  dialog.value?.querySelector('[aria-selected=true]')?.scrollIntoView({block:'nearest'})
}

/** 结果打开前先移除模态遮罩，避免抢占原生播放层的键盘焦点。 */
function choose(hit?:SearchHit) {
  if (hit) {
    dialog.value?.close()
    emit('pick',hit)
  }
}

defineExpose({show})
onBeforeUnmount(clear)
</script>

<template>
  <dialog class="finder" ref="dialog" :aria-label="t('findAll')" @keydown.esc.prevent="dialog?.close()" @close="query='';clear()">
    <div class="row">
      <Search/>
      <input type="search" data-testid="find-term" v-model="query" ref="input" maxlength="128" :placeholder="t('findAll')" :aria-label="t('findAll')" role="combobox"
        :aria-expanded="!!results.length" aria-controls="find-hits" :aria-activedescendant="results.length?'hit-'+selected:undefined"
        @keydown.down.prevent="move(1)" @keydown.up.prevent="move(-1)" @keydown.enter="!$event.isComposing && choose(results[selected])"/>
      <button :aria-label="t('close')" @click="dialog?.close()"><X/></button>
    </div>
    <small role="status">{{t(failed?'error.storage':pending?'loading':query.trim() && !results.length?'noItems':'findScope')}}</small>
    <div id="find-hits" role="listbox" :aria-label="t('findAll')">
      <button v-for="(hit,index) in results" :id="'hit-'+index" :key="JSON.stringify([hit.id,hit.item.key])" data-testid="find-hit"
        role="option" :aria-selected="selected===index" @pointermove="selected=index" @click="choose(hit)">
        <span class="cover"><Artwork :id="hit.id" :item="hit.item" wide/></span>
        <span class="cut">{{hit.item.name}}<small>{{[names.get(hit.id),hit.item.detail].filter(Boolean).join(' · ')}}</small></span>
      </button>
    </div>
  </dialog>
</template>

<style scoped>
.finder { width: min(640px,80vw); padding: 18px }
.finder input { flex: 1; background: transparent; border: none; padding: 9px; font-size: 18px }
.finder>small { display: block; margin: 12px 0 4px }
[role=listbox] { max-height: 58vh; overflow-y: auto }
[role=option] { width: 100%; text-align: left; justify-content: start; gap: 16px; background: transparent; transition-property: color,scale }
[role=option]:hover:not([aria-selected=true]) { background: transparent }
[aria-selected=true] { background: var(--tint); color: var(--accent) }
.cover { width: 92px; flex: none; margin: 0; border-radius: 7px }
.cut small { display: block; margin-top: 4px }
</style>
