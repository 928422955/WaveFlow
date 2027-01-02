<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ChevronDown, ChevronUp, X } from 'lucide-vue-next'
import { useI18n } from 'vue-i18n'
import { dialogueMatches } from '../model/dialogueSearch'

const props=defineProps<{lines:{text:string}[]}>()
const query=defineModel<string>({required:true})
const emit=defineEmits<{locate:[index?:number],jump:[index:number],close:[]}>()
const {t}=useI18n()
const input=ref<HTMLInputElement>()
const matches=computed(()=>dialogueMatches(props.lines,query.value))
const cursor=ref(0)
watch(matches,()=>{
  cursor.value=0
  emit('locate',matches.value[0])
})
onMounted(()=>input.value?.focus({preventScroll:true}))

function move(delta:number) {
  const count=matches.value.length
  if (count) {
    cursor.value=(cursor.value+delta+count)%count
    emit('locate',matches.value[cursor.value])
  }
}

function keydown(event:KeyboardEvent) {
  if (event.isComposing) {
    return
  }
  if (event.key==='Enter' && matches.value.length) {
    event.preventDefault()
    emit('jump',matches.value[cursor.value])
  } else if (event.key==='ArrowDown' || event.key==='ArrowUp') {
    event.preventDefault()
    move(event.key==='ArrowDown'?1:-1)
  }
}
</script>

<template>
  <div class="panel-head dialogue-search">
    <input ref="input" v-model="query" type="search" class="spacer" data-testid="dialogue-query" maxlength="160"
      :placeholder="t('findDialogue')" :aria-label="t('findDialogue')" @keydown.stop="keydown"/>
    <small v-if="query.trim()" aria-live="polite">{{matches.length?cursor+1:0}}/{{matches.length}}</small>
    <button :disabled="!matches.length" :aria-label="t('previousLine')" @click="move(-1)"><ChevronUp/></button>
    <button :disabled="!matches.length" :aria-label="t('nextLine')" @click="move(1)"><ChevronDown/></button>
    <button :aria-label="t('goBack')" @click="emit('close')"><X/></button>
  </div>
</template>

<style scoped>
.dialogue-search { gap: 2px }
.dialogue-search input { min-width: 0; font-size: 13px; padding: 7px 9px; border: 1px solid var(--line); background: var(--surface); border-radius: 9px }
.dialogue-search small { font-variant-numeric: tabular-nums; margin-inline: 4px }
</style>
