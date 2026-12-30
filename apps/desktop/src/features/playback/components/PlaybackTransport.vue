<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import { RotateCcw, RotateCw, SkipBack, SkipForward } from 'lucide-vue-next'

defineProps<{
  queueSize:number
  activeIndex:number
  showPlay:boolean
  disabled:boolean
  backStep:number
  forwardStep:number
}>()
const emit=defineEmits<{step:[offset:-1|1];toggle:[];skip:[seconds:number]}>()
const {t}=useI18n()
</script>

<template>
  <div class="row transport">
    <button v-if="queueSize>1" :aria-label="t('prev')" :disabled="activeIndex<=0" @click="emit('step',-1)"><SkipBack/></button>
    <button class="skip" data-testid="skip-back" :aria-label="t('earlier',{count:backStep})" data-key="←" @click="emit('skip',-backStep)"><RotateCcw/><span>{{backStep}}</span></button>
    <button class="toggle" data-testid="toggle" :disabled="disabled" :aria-label="t(showPlay?'playing':'pause')" :data-key="t('spaceKey')" @click="emit('toggle')">
      <svg viewBox="0 0 40 40" fill="currentColor" aria-hidden="true">
        <path v-if="showPlay" d="M8 7.8Q8 2 13 4.8L35 17.1Q40 20 35 22.9L13 35.2Q8 38 8 32.2Z"/>
        <g v-else>
          <rect x="7" y="5" width="10" height="30" rx="3"/>
          <rect x="23" y="5" width="10" height="30" rx="3"/>
        </g>
      </svg>
    </button>
    <button class="skip" data-testid="skip-forward" :aria-label="t('later',{count:forwardStep})" data-key="→" @click="emit('skip',forwardStep)"><RotateCw/><span>{{forwardStep}}</span></button>
    <button v-if="queueSize>1" data-testid="queue-next" :aria-label="t('next')" :disabled="activeIndex<0||activeIndex+1>=queueSize" @click="emit('step',1)"><SkipForward/></button>
  </div>
</template>
