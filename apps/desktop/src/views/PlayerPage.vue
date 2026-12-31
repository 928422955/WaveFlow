<script setup lang="ts">
import Player from '@/features/playback/components/Player.vue'
import { useDesktopPart } from '@/desktop/context'

const playback=useDesktopPart('playback')
const {
  playing,intent,queue,shelf,dragging,leavePlayer,fail,renewPlayback
}=playback
</script>

<template>
  <Player v-if="playing" :ref="playback.player" :item="playing" :intent="intent" :queue="queue" :account="shelf" :dragging="dragging" @detach="playback.detachPlayer" @close="leavePlayer" @change="intent=undefined;playing=$event" @storage-error="fail('storage')" @renew="renewPlayback" />
</template>
