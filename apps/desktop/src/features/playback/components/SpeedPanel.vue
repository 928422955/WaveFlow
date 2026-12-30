<script setup lang="ts">
import { ListboxContent, ListboxItem, ListboxRoot } from 'reka-ui'
import { Check } from 'lucide-vue-next'
import { usePlaybackUi } from '../composables/playbackContext'

const ui=usePlaybackUi('speed')
const {
  state,t,speeds,chooseSpeed
}=ui
</script>

<template>
  <ListboxRoot class="speed-root" :model-value="String(state?.speed??1)" selection-behavior="replace" highlight-on-hover loop>
    <ListboxContent class="panel-scroll" :aria-label="t('speed')">
      <ListboxItem v-for="rate in speeds" :key="rate.value" :value="rate.value" :data-testid="'speed-'+rate.value" class="choice-entry" @select="chooseSpeed(rate.value)">
        {{rate.label}}<Check v-if="Number(rate.value)===state?.speed"/>
      </ListboxItem>
    </ListboxContent>
  </ListboxRoot>
</template>

<style scoped>
.speed-root { display: flex; flex-direction: column; min-height: 0 }
.speed-root .choice-entry[data-highlighted] { background: #ffffff17 }
</style>
