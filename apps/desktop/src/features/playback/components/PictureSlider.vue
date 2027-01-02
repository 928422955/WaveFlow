<script setup lang="ts">
defineProps<{label:string;testId:string;value:number;min:number;max:number;step?:number;unit?:string;disabled?:boolean}>()
const emit=defineEmits<{change:[value:number]}>()
</script>

<template>
  <label class="picture-slider">
    <span>{{label}}</span><output>{{value}}{{unit}}</output>
    <input type="range" :aria-label="label" :data-testid="testId" :min="min" :max="max" :step="step" :disabled="disabled"
      :value="value" :style="{'--fill':(value-min)/(max-min)*100+'%'}" @input="emit('change',($event.target as HTMLInputElement).valueAsNumber)"/>
  </label>
</template>

<style scoped>
.picture-slider { display: grid; grid-template-columns: 1fr auto; align-items: center }
.picture-slider input { grid-column: 1/-1; width: 100%; margin-inline: 0 }
.picture-slider output { color: var(--muted) }
.picture-slider:has(:disabled) { opacity: .5 }
</style>
