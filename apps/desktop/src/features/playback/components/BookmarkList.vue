<script setup lang="ts">
import { nextTick, ref, watch } from 'vue'
import { Bookmark, Check, Pencil, X } from 'lucide-vue-next'
import { clock } from '@/shared/media/domain'
import { usePlaybackUi } from '../composables/playbackContext'

const {bookmarks,bookmarkNames,renameBookmark,jumpBookmark,updateBookmark,canSeek,t}=usePlaybackUi('queue')
const editing=ref<number>()
const draft=ref('')
const root=ref<HTMLElement>()

async function edit(time:number) {
  editing.value=time
  draft.value=bookmarkNames.value.get(time)??''
  await nextTick()
  root.value?.querySelector('input')?.select()
}

async function finish(save:boolean) {
  const time=editing.value
  if (time===undefined || (save && !renameBookmark(time,draft.value))) {
    return
  }
  editing.value=undefined
  await nextTick()
  root.value?.querySelector<HTMLButtonElement>('[data-edit="'+time+'"]')?.focus({preventScroll:true})
}

watch(bookmarks,()=>{editing.value=undefined})

function keydown(event:KeyboardEvent) {
  if (!event.isComposing && (event.key==='Enter' || event.key==='Escape')) {
    event.preventDefault()
    void finish(event.key==='Enter')
  }
}
</script>

<template>
  <div ref="root" class="bookmark-list">
    <div v-for="time in bookmarks" :key="time" class="row bookmark" :class="{editing:editing===time}">
      <template v-if="editing===time">
        <input v-model="draft" class="spacer" data-testid="bookmark-name" :placeholder="clock(time)" :aria-label="t('renameMark')" maxlength="40"
          @keydown.stop="keydown"/>
        <button :aria-label="t('saveMark')" :title="t('saveMark')" @click="finish(true)"><Check/></button>
        <button :aria-label="t('cancel')" :title="t('cancel')" @click="finish(false)"><X/></button>
      </template>
      <template v-else>
        <button data-testid="bookmark-jump" :disabled="!canSeek"
          :title="[bookmarkNames.get(time),t('jumpBookmark',{time:clock(time)})].filter(Boolean).join(' · ')" @click="jumpBookmark(time)">
          <span v-if="bookmarkNames.has(time)" class="cut">{{bookmarkNames.get(time)}}</span><Bookmark v-else/><time>{{clock(time)}}</time>
        </button>
        <button data-testid="bookmark-rename" :data-edit="time" :aria-label="t('renameMark')+' '+clock(time)" :title="t('renameMark')" @click="edit(time)"><Pencil/></button>
        <button data-testid="bookmark-remove" :aria-label="t('removeBookmark',{time:clock(time)})" :title="t('removeBookmark',{time:clock(time)})" @click="updateBookmark(time)"><X/></button>
      </template>
    </div>
  </div>
</template>

<style scoped>
.bookmark { max-width: 100% }
.bookmark.editing { width: 100% }
.bookmark button:first-child { min-width: 0 }
.bookmark input { min-width: 0; padding: 6px 9px; font-size: 13px; border: 1px solid var(--line); background: var(--surface); border-radius: 9px }
.bookmark time,.bookmark button:not(:first-child) { flex: none }
</style>
