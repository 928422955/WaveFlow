<script setup lang="ts">
import { Check, ChevronDown } from 'lucide-vue-next'
import { SelectContent, SelectItem, SelectItemIndicator, SelectItemText, SelectPortal, SelectRoot, SelectTrigger, SelectValue, SelectViewport } from 'reka-ui'

defineOptions({inheritAttrs:false})
defineProps<{modelValue?:string,options:{value:string,label:string,detail?:string}[],label:string,testId:string,compact?:boolean,disabled?:boolean}>()
const emit=defineEmits<{'update:modelValue':[value:string],opened:[open:boolean]}>()
</script>

<template>
  <SelectRoot :model-value="modelValue" :disabled="disabled" @update:model-value="emit('update:modelValue',String($event))" @update:open="emit('opened',$event)">
    <SelectTrigger v-bind="$attrs" class="choice-trigger" :aria-label="label" :data-testid="testId" :data-value="modelValue">
      <slot/><SelectValue class="cut" :placeholder="label"/><ChevronDown v-if="!compact"/>
    </SelectTrigger>
    <SelectPortal>
      <SelectContent position="popper" :side-offset="6" :collision-padding="12" class="choice-list" :data-testid="testId+'-menu'">
        <SelectViewport class="choice-viewport">
          <SelectItem v-for="option in options" :key="option.value" :value="option.value" class="choice-entry" :title="option.label" :aria-label="option.detail?option.label+' · '+option.detail:undefined" :data-testid="testId+'-'+option.value">
            <SelectItemText class="cut">{{option.label}}</SelectItemText>
            <small v-if="option.detail" class="choice-detail">{{option.detail}}</small>
            <SelectItemIndicator><Check/></SelectItemIndicator>
          </SelectItem>
        </SelectViewport>
      </SelectContent>
    </SelectPortal>
  </SelectRoot>
</template>

<style>
.choice-trigger { background: transparent; font-weight: 500; font-size: 14px; padding: 7px 10px; min-width: 0; border-radius: 18px; gap: 6px }
.choice-trigger:is(:hover,[data-state=open]) { background: #ffffff12 }
.choice-trigger svg:last-child { width: 14px; height: 14px; opacity: .75; transition: rotate .18s var(--ease) }
.choice-trigger[data-state=open] svg:last-child { rotate: 180deg }
.choice-list {
  box-sizing: border-box;
  min-width: max(122px,var(--reka-select-trigger-width));
  max-width: min(360px,70vw);
  max-height: min(360px,var(--reka-select-content-available-height));
  padding: 5px;
  overflow: hidden;
  background: var(--menu);
  border-radius: 16px;
  box-shadow: var(--lift);
  transform-origin: var(--reka-select-content-transform-origin);
  animation: choice-in .16s var(--ease);
  color: white;
  z-index: 50;
}
.choice-viewport { overscroll-behavior: contain }
.choice-entry { cursor: pointer; padding: 8px 11px; min-height: 20px; font-size: 14px; display: flex; align-items: center; justify-content: space-between; gap: 15px; border-radius: 11px; transition: background-color .12s; outline: none }
.choice-list .choice-entry[data-highlighted] { background: #ffffff17 }
.choice-entry[data-state=checked] { color: var(--accent) }
.choice-entry:has(.choice-detail) { display: grid; grid-template-columns: 1fr auto 15px; gap: 10px; min-height: 24px; font-variant-numeric: tabular-nums }
.choice-detail { color: #fffb; font-size: 12px; white-space: nowrap }
.choice-entry[data-state=checked] .choice-detail { color: inherit }
.choice-entry svg { display: block; width: 15px; height: 15px; stroke-width: 2.3 }
@keyframes choice-in { from { opacity: 0; transform: scale(.95) } }
</style>
