<script setup lang="ts">
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import { ArrowLeft, ArrowRight, ChevronRight, RotateCcw, SkipBack, SkipForward, X } from 'lucide-vue-next'
import { usePlaybackUi } from '../composables/playbackContext'

const ui=usePlaybackUi('subtitleStyle')
const {
  t,styling,bitmapSub,subPreset,scale,subPosition,state,primarySubtitle,resetSubtitles,panel,presetOptions,
  adjust,action,value,adjustDelay,selectedSub,jumpLine,dialogue,displayedSub,secondaryOptions,
  secondaryValue,menuOpen,chooseSecondary,applying,sourceError
}=ui
</script>

<template>
  <div class="track-root">
    <div class="panel-head">
      <button data-testid="style-back" :aria-label="t('goBack')" @click="styling=false"><ArrowLeft/></button>
      <strong class="spacer">{{t('subStyle')}}</strong>
      <button data-testid="sub-reset" :aria-label="t('resetSub')" :disabled="(!!bitmapSub || subPreset==='standard') && scale===1 && subPosition===100 && !state?.subDelay && !primarySubtitle?.calibrated" @click="resetSubtitles"><RotateCcw/></button>
      <button :aria-label="t('close')" @click="panel=undefined"><X/></button>
    </div>
    <div class="style-pane panel-scroll subtitle-style">
      <div v-if="!bitmapSub" class="sub-samples" data-testid="sub-preset" :data-value="subPreset" role="group" :aria-label="t('subPreset')">
        <button v-for="option in presetOptions" :key="option.value" :data-testid="'sub-preset-'+option.value" :class="option.value"
          :aria-pressed="subPreset===option.value" @click="adjust('subPreset',option.value)">
          <span aria-hidden="true">Aa</span>
          {{option.label}}
        </button>
      </div>
      <label class="sub-slider">{{t(bitmapSub?'subZoom':'subSize')}}
        <input data-testid="sub-scale" type="range" min="0.5" max="2.5" step="0.1" :style="{'--fill':(scale-0.5)*50+'%'}" v-model.number="scale" @input="action('scale',value($event))"/>
        <span>{{scale.toFixed(1)}}×</span>
      </label>
      <label class="sub-slider">{{t('subPlacement')}}
        <input data-testid="sub-position" type="range" min="0" max="100" :style="{'--fill':subPosition+'%'}" v-model.number="subPosition" @input="action('subPosition',value($event))"/>
        <span>{{subPosition}}%</span>
      </label>
      <div class="sub-timing">
        <button data-testid="delay-minus" :aria-label="t('earlierSub')" @click="adjustDelay((state?.subDelay??0)-0.1)"><ArrowLeft/>{{t('subEarlier')}}</button>
        <label>
          <input data-testid="delay" :aria-label="t('delay')" type="number" min="-60" max="60" step="0.1" :value="(state?.subDelay??0).toFixed(1)" @change="adjustDelay(value($event))"/>
          {{t('secondUnit')}}
        </label>
        <button data-testid="delay-plus" :aria-label="t('laterSub')" @click="adjustDelay((state?.subDelay??0)+0.1)">{{t('subLater')}}<ArrowRight/></button>
      </div>
      <div v-if="selectedSub" class="line-jump">
        <button data-testid="previous-line" @click="jumpLine(false)"><SkipBack/>{{t('previousLine')}}</button>
        <button data-testid="next-line" @click="jumpLine(true)">{{t('nextLine')}}<SkipForward/></button>
      </div>
      <button v-if="primarySubtitle?.external && !bitmapSub" data-testid="dialogue" @click="dialogue=true">
        <span class="spacer">{{t('dialogue')}}</span><ChevronRight/>
      </button>
      <div v-if="displayedSub && secondaryOptions.length>1" class="row second-track">
        <small class="spacer">{{t('secondSub')}}</small>
        <ChoiceMenu test-id="secondary-sub" :label="t('secondSub')" :model-value="secondaryValue" :options="secondaryOptions" @opened="menuOpen=$event" @update:model-value="chooseSecondary"/>
      </div>
      <small v-if="applying" role="status">{{t('loading')}}</small>
      <small v-else-if="sourceError && displayedSub" role="status">{{t('subtitleUnavailable')}}</small>
    </div>
  </div>
</template>
