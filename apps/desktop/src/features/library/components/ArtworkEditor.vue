<script setup lang="ts">
import { ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ImagePlus, X } from 'lucide-vue-next'
import { artChoice, changeArt } from '../model/customArt'
import type { Card } from '@/shared/media/domain'
import Artwork from './Artwork.vue'

const props=defineProps<{id:string,item:Card}>()
const {t}=useI18n()
const dialog=ref<HTMLDialogElement>()
const opened=ref(false)
const busy=ref(false)
const failed=ref(false)
const slots=[{wide:false,label:'artPoster'},{wide:true,label:'artBackdrop'}]

/** 仅打开编辑器时挂载预览，避免片库额外加载大图。 */
function show() {
  opened.value=true
  failed.value=false
  dialog.value?.showModal()
}

/** 取消文件选择时保留当前预览；失败后仍可重新选图或恢复默认。 */
async function update(wide:boolean,reset=false) {
  if (busy.value) {
    return
  }
  busy.value=true
  failed.value=false
  try {
    await changeArt(props.id,props.item,wide,reset)
  } catch {
    failed.value=true
  } finally {
    busy.value=false
  }
}
</script>

<template>
  <button :aria-label="t('editArtwork')" :data-tip="t('editArtwork')" data-testid="edit-art" @click="show"><ImagePlus/></button>
  <Teleport to="body">
    <dialog ref="dialog" class="art-editor" aria-labelledby="art-title" @close="opened=false">
      <header class="row"><h2 class="cut" id="art-title">{{t('editArtwork')}} · {{item.name}}</h2>
        <button :aria-label="t('close')" data-testid="art-close" @click="dialog?.close()"><X/></button>
      </header>
      <div v-if="opened" class="previews">
        <div v-for="{label,wide} in slots" :key="label">
          <button class="preview" :data-testid="label" :disabled="busy" @click="update(wide)">
            <span class="cover">
              <Artwork v-if="artChoice(id,item,wide) || (wide?item.feature?.backdrop:item.feature?.cover)" :item="item" :id="id" :wide="wide"/>
              <ImagePlus v-else/>
            </span>
            {{t(label)}}
          </button>
          <button v-if="artChoice(id,item,wide)" class="restore" :data-testid="'reset-'+label" :disabled="busy" @click="update(wide,true)">{{t('resetArtwork')}}</button>
          <small v-if="artChoice(id,item,wide)?.missing">{{t('artMissing')}}</small>
        </div>
      </div>
      <small v-if="failed" role="alert">{{t('artFailed')}}</small>
    </dialog>
  </Teleport>
</template>

<style scoped>
.art-editor { width: min(490px,84vw); padding: 20px; background: var(--menu) }
.art-editor h2 { font-size: 17px }
.previews { display: grid; grid-template-columns: 3fr 8fr; gap: 16px; margin-top: 16px; text-align: center }
.preview { width: 100%; flex-direction: column; background: transparent; font-size: 14px; padding: 0 }
.preview .cover { width: 100%; display: grid; place-items: center; background: #ffffff0d }
.previews>div:first-child .cover { aspect-ratio: 2/3 }
.preview:hover .cover { box-shadow: 0 0 0 2px var(--accent) }
.restore { background: transparent; color: var(--accent); font-size: 13px }
.art-editor small { display: block; margin-top: 8px; color: var(--muted) }
</style>
