<script setup lang="ts">
import { computed } from 'vue'
import type { Chapter } from '../model/segments'

const props=defineProps<{duration:number;chapters:Chapter[];bookmarks:number[]}>()
const ticks=computed(()=>props.chapters.filter(chapter=>chapter.time>0 && chapter.time<props.duration)
  .slice(0,200).map(chapter=>100*chapter.time/props.duration+'%'))
</script>

<template>
  <span v-for="(tick,index) in ticks" :key="'chapter-'+index" class="chapter-mark" :style="{left:tick}"></span>
  <span v-for="time in bookmarks" :key="'bookmark-'+time" class="bookmark-mark" :style="{left:100*time/(duration||1)+'%'}" aria-hidden="true"></span>
</template>
