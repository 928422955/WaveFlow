<script setup lang="ts">
import {onMounted,onBeforeUnmount,ref} from 'vue'
import {CloudOff} from 'lucide-vue-next'
import lottie from 'lottie-web/build/player/lottie_light'
import scene from '../../../android/app/src/main/res/raw/offline_signal.json'
const host=ref<HTMLElement>()
const failed=ref(false)
const motion=window.matchMedia('(prefers-reduced-motion: reduce)')
let animation:ReturnType<typeof lottie.loadAnimation>|undefined
function sync(){
  if(motion.matches){animation?.goToAndStop(48,true)}else{animation?.play()}
}
onMounted(()=>{
  if(!host.value){return}
  try{
    animation=lottie.loadAnimation({container:host.value,renderer:'svg',animationData:structuredClone(scene),loop:false,autoplay:false})
    motion.addEventListener('change',sync)
    sync()
  }catch{failed.value=true}
})
onBeforeUnmount(()=>{
  motion.removeEventListener('change',sync)
  animation?.destroy()
})
</script>
<template>
  <CloudOff v-if="failed"/><div v-else ref="host" aria-hidden="true" data-testid="offline-signal" class="signal"/>
</template>
<style scoped>
.signal {width:min(210px,35vw,32vh);aspect-ratio:600/416}
</style>
