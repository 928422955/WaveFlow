<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import { X } from 'lucide-vue-next'

defineProps<{title:string;secondsLeft:number;countdownMs:number}>()
const emit=defineEmits<{play:[];cancel:[]}>()
const {t}=useI18n()
</script>

<template>
  <div class="up-next row" data-testid="up-next" :style="{'--countdown':countdownMs+'ms'}">
    <button :aria-label="t('upNext',{seconds:secondsLeft})" :title="title" @click="emit('play')">
      <span class="countdown" aria-hidden="true">
        <svg viewBox="0 0 24 24" fill="none"><circle cx="12" cy="12" r="10"/><circle cx="12" cy="12" r="10" pathLength="1"/></svg>
        {{secondsLeft}}
      </span>
      {{t('next')}}
    </button>
    <button data-testid="cancel-next" :aria-label="t('cancel')" :data-tip="t('cancel')+' · Esc'" @click="emit('cancel')"><X/></button>
  </div>
</template>
