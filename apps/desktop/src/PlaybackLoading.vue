<script setup lang="ts">
import { ref, watch } from 'vue'
import { AnimatePresence, motion } from 'motion-v'
import { useI18n } from 'vue-i18n'

const props=defineProps<{pending:boolean}>()
const {t}=useI18n()
const visible=ref(false)

watch(()=>props.pending,(pending,previous,cleanup)=>{
  if (!pending) {
    visible.value=false
    return
  }
  const timer=window.setTimeout(()=>{visible.value=true},220)
  cleanup(()=>window.clearTimeout(timer))
},{immediate:true})
</script>

<template>
  <div class="loading-layer">
    <AnimatePresence>
      <motion.div v-if="visible" key="loading" class="loading-orbit" role="status" :aria-label="t('buffering')" data-testid="buffering"
        :initial="{opacity:0}" :animate="{opacity:1}" :exit="{opacity:0}">
        <svg viewBox="0 0 44 44" fill="none" stroke="currentColor" stroke-linecap="round" stroke-width="3.6" aria-hidden="true">
          <path v-for="step in 12" :key="step" d="M22 4.5v7" :opacity="step/12" :transform="'rotate('+step*30+' 22 22)'"/>
        </svg>
      </motion.div>
    </AnimatePresence>
  </div>
</template>

<style scoped>
.loading-layer { position: absolute; inset: 0; display: grid; place-items: center; pointer-events: none }
.loading-orbit svg { display: block; width: 36px; height: 36px; filter: drop-shadow(0 1px 2px #0009); animation: orbit .85s steps(12) infinite }
@keyframes orbit { to { rotate: 360deg } }
@media (prefers-reduced-motion: reduce) {
  .loading-orbit svg { animation: none }
}
</style>
