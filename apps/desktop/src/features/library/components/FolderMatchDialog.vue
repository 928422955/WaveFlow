<script setup lang="ts">
import { ref, shallowRef, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { Check } from 'lucide-vue-next'
import { useDesktopPart } from '@/desktop/context'
import { folderHint } from '../model/seasonFolders'
import type { Item } from '@/shared/media/domain'
import LibraryDialog from './LibraryDialog.vue'

const {t}=useI18n()
const {editing,links,save,search}=useDesktopPart('folders')
const dialog=ref<InstanceType<typeof LibraryDialog>>()
const term=ref('')
const number=ref<number|string>('')
const selected=shallowRef<Item>()
const rows=shallowRef<Item[]>([])
const pending=ref(false)
const failed=ref(false)

watch(editing,folder=>{
  if (!folder) {
    dialog.value?.close()
    return
  }
  const link=links.get(folder.key)
  selected.value=link?.show
  term.value=''
  number.value=link?.season??folderHint(folder.name)?.season??''
  void dialog.value?.showModal()
})

watch([editing,term],([folder,query],_,cleanup)=>{
  if (!folder) {
    return
  }
  let valid=true
  failed.value=false
  pending.value=true
  rows.value=[]
  const timer=window.setTimeout(async()=>{
    try {
      const result=await search(query)
      if (valid) {
        rows.value=result
      }
    } catch {
      if (valid) {
        failed.value=true
      }
    } finally {
      if (valid) {
        pending.value=false
      }
    }
  },query?140:0)
  cleanup(()=>{
    valid=false
    window.clearTimeout(timer)
  })
})

function apply() {
  if (editing.value && selected.value && save(editing.value,selected.value,Number(number.value))) {
    dialog.value?.close()
  }
}
</script>

<template>
  <LibraryDialog ref="dialog" aria-labelledby="folder-title" @close="editing=undefined">
    <h2 id="folder-title">{{t('folderMatch')}}</h2>
    <p class="cut" :title="editing?.name">{{editing?.name}}</p>
    <form @submit.prevent="apply">
      <input v-model="term" data-testid="folder-search" type="search" :placeholder="t('folderSearch')" :aria-label="t('folderSearch')" autofocus @input="selected=undefined"/>
      <div class="matches">
        <small v-if="!rows.length">{{t(pending?'loading':failed?'error.storage':'folderNoShows')}}</small>
        <button v-for="show in rows" :key="show.key" type="button" class="row" data-testid="folder-show"
          :aria-pressed="show.key===selected?.key" @click="selected=show">
          <span class="cut">{{show.name}} <small>{{show.detail}}</small></span><Check v-if="show.key===selected?.key"/>
        </button>
      </div>
      <label class="row">{{t('folderSeason')}}<input v-model.number="number" data-testid="folder-number" required type="number" min="1" max="999"/></label>
      <div class="row">
        <button type="button" @click="dialog?.close()">{{t('cancel')}}</button>
        <button class="accent" data-testid="folder-save" :disabled="!number || !selected">{{t('apply')}}</button>
      </div>
    </form>
  </LibraryDialog>
</template>

<style scoped>
.matches { height: min(220px,32vh); overflow-y: auto }
.matches button { width: 100%; padding: 9px 12px; border-radius: 10px; background: transparent }
.matches button:hover { background: #ffffff0c }
.matches [aria-pressed=true] { color: var(--accent) }
input[type=number] { width: 86px; flex: none }
</style>
