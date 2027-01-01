<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import { fontLanguages, readCaptionStyle } from '@/shared/media/captionStyle'

const props=defineProps<{scale:number}>()
const emit=defineEmits<{reset:[]}>()
const {t}=useI18n()
const language=ref('default')
const languages=computed(()=>fontLanguages.map((value,index)=>({value,label:t(['settings.general','chinese','english','japanese','korean'][index])})))
const style=reactive(readCaptionStyle(localStorage.getItem('captionStyle')))
watch(style,()=>localStorage.setItem('captionStyle',JSON.stringify(style)))
const preview=computed(()=>({
  fontFamily:style.fonts[language.value]||style.fonts.default||'sans-serif',
  fontSize:20*props.scale+'px',fontWeight:style.bold?700:400,color:style.color,
  WebkitTextStroke:style.outline+'px '+style.border,
  backgroundColor:style.background+Math.round(style.opacity*255/100).toString(16).padStart(2,'0'),
  textShadow:style.opacity?'none':style.offset+'px '+style.offset+'px '+style.shadow
}))
function reset() {
  localStorage.removeItem('captionStyle')
  emit('reset')
}
</script>

<template>
  <div class="sample caption-preview"><span :style="preview">{{t('settings.preview')}}</span></div>
  <div class="pref">
    <ChoiceMenu v-model="language" test-id="caption-language" :options="languages" :label="t('language')"/>
    <input v-model="style.fonts[language]" data-testid="caption-font" class="font" :aria-label="t('captionFont')" maxlength="40" :placeholder="style.fonts.default||t('captionFont')"/>
  </div>
  <label class="pref auth-choice">{{t('captionBold')}}<input type="checkbox" role="switch" v-model="style.bold"/></label>
  <label class="pref">{{t('captionColor')}}<input type="color" v-model="style.color"/></label>
  <div class="pref">{{t('captionStroke')}}<span class="row">
    <input type="range" min="0" max="6" step=".05" v-model.number="style.outline" :aria-label="t('captionStroke')"/>
    <output>{{style.outline}}</output><input type="color" v-model="style.border" :aria-label="t('captionStroke')"/>
  </span></div>
  <div class="pref">{{t('captionBox')}}<span class="row">
    <input type="range" min="0" max="100" v-model.number="style.opacity" :aria-label="t('captionBox')"/>
    <output>{{style.opacity}}%</output><input type="color" v-model="style.background" :aria-label="t('captionBox')"/>
  </span></div>
  <div class="pref">{{t(style.opacity?'boxPadding':'captionShadow')}}<span class="row">
    <input type="range" min="0" max="8" v-model.number="style.offset" :aria-label="t(style.opacity?'boxPadding':'captionShadow')"/>
    <output>{{style.offset}}</output><input v-if="!style.opacity" type="color" v-model="style.shadow" :aria-label="t('captionShadow')"/>
  </span></div>
  <label class="pref auth-choice">{{t('forceAss')}}<input type="checkbox" role="switch" v-model="style.force"/></label>
  <button class="accent" data-testid="caption-reset" @click="reset">{{t('resetSub')}}</button>
</template>

<style scoped>
.caption-preview { position: sticky; top: 0; z-index: 1; paint-order: stroke fill; overflow-wrap: anywhere }
.font { background: #ffffff0d; padding: 8px 12px; border-radius: 8px; width: 50% }
input[type=color] { width: 36px; border: 0; padding: 2px; background: transparent; cursor: pointer }
</style>
