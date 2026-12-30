<script setup lang="ts">
import { computed } from 'vue'
import { clock } from '@/shared/media/domain'
import type { PlaybackClockView } from '../composables/usePlaybackSnapshot'

const props=defineProps<{timeline:PlaybackClockView;chapter?:string}>()
const current=computed(()=>clock(props.timeline.position))
const remaining=computed(()=>'−'+clock(props.timeline.duration-props.timeline.position))
</script>

<template>
  <div class="timecode">
    <time :title="chapter">{{current}}</time>
    <time :title="remaining">{{clock(timeline.duration)}}</time>
  </div>
</template>
