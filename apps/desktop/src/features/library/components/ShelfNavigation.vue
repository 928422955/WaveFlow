<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import { ChevronLeft, ChevronRight } from 'lucide-vue-next'

defineProps<{overflow?:{prev:boolean;next:boolean}}>()
const {t}=useI18n()

/** 按可见宽度翻动一个分区，保留少量重叠以便用户跟踪位置。 */
function slide(event:MouseEvent,direction:number) {
  const rail=(event.currentTarget as HTMLElement).closest('.shelf')?.querySelector('.rail')
  if (rail) {
    rail.scrollBy({left:direction*rail.clientWidth*0.84,behavior:matchMedia('(prefers-reduced-motion: reduce)').matches?'instant':'smooth'})
  }
}
</script>

<template>
  <button v-if="overflow?.prev" class="slide prev" :aria-label="t('prevPage')" @click="slide($event,-1)"><ChevronLeft/></button>
  <button v-if="overflow?.next" class="slide next" :aria-label="t('nextPage')" @click="slide($event,1)"><ChevronRight/></button>
</template>
