<script setup lang="ts">
import { onMounted } from 'vue'
import { usePlaybackUi } from '../composables/playbackContext'
import PictureSlider from './PictureSlider.vue'

const {t,live,adjustmentFailed}=usePlaybackUi('picture')
const {library,settings,update}=live
onMounted(()=>{void live.load()})
function select(id:string) {
  const current=settings.value
  if (current) {
    const ids=current.ids.includes(id)?current.ids.filter(item=>item!==id):[...current.ids,id]
    update({...current,ids})
  }
}
</script>

<template>
  <template v-if="settings">
    <div class="style-pane picture-sliders">
      <PictureSlider :label="t('sharpness')" test-id="live-sharpen" :value="settings.sharpen" :min="0" :max="100" unit="%"
        :disabled="settings.bypass" @change="update({...settings,sharpen:$event},true)"/>
    </div>
    <label v-for="shader in library" :key="shader.id" class="row playback-switch">
      <span class="spacer cut" :title="shader.name">{{shader.name}}</span>
      <input type="checkbox" role="switch" :disabled="settings.bypass" :checked="settings.ids.includes(shader.id)" @change="select(shader.id)"/>
    </label>
    <label class="row playback-switch">
      <span class="spacer">{{t('compareOriginal')}}</span>
      <input type="checkbox" role="switch" data-testid="picture-bypass" :checked="settings.bypass" @change="update({...settings,bypass:!settings.bypass})"/>
    </label>
  </template>
  <small v-else-if="!adjustmentFailed" role="status">{{t('loading')}}</small>
</template>
