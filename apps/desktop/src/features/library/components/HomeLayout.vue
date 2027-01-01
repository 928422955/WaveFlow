<script setup lang="ts">
import { ref } from 'vue'
import { ChevronRight, Eye, EyeOff, GripVertical, RotateCcw, SlidersHorizontal, X } from 'lucide-vue-next'
import { ReorderGroup, ReorderItem } from 'motion-v'
import { useI18n } from 'vue-i18n'
import { homeLayout, type HomeLayout } from '../model/discovery'

const props=defineProps<{unified:boolean,settings?:boolean}>()
const layout=defineModel<HomeLayout>({required:true})
const posterSize=defineModel<string>('posterSize')
const dialog=ref<HTMLDialogElement>()
const editing=ref(false)
const clips=ref(localStorage.getItem('poster.clip')!=='off')
const remote=ref(localStorage.getItem('poster.network')==='on')
function toggleRemote(){
  remote.value=!remote.value
  localStorage.setItem('poster.network',remote.value?'on':'off')
}
function toggleClips(){
  clips.value=!clips.value
  localStorage.setItem('poster.clip',clips.value?'on':'off')
}
const {t}=useI18n()
const posterSizes=['compact','regular','large'] as const

/** 排序只改变显示顺序，不改变各栏目的可见性。 */
function reorder(order:string[]) {
  layout.value={...layout.value,order}
}

/** 至少保留一个栏目；隐藏不删除内容。 */
function toggle(name:string) {
  const {order,hidden}=layout.value
  const next=hidden.includes(name)?hidden.filter(entry=>entry!==name):[...hidden,name]
  if (next.length<order.length) {
    layout.value={order,hidden:next}
  }
}
</script>

<template>
  <button v-if="settings" class="pref-link" data-testid="settings-layout" @click="dialog?.showModal();editing=true">{{t('settings.customize')}}<ChevronRight/></button>
  <button v-else data-testid="home-layout" :aria-label="t('editHome')" @click="dialog?.showModal();editing=true"><SlidersHorizontal/></button>
  <Teleport to="body">
    <dialog ref="dialog" class="home-layout" aria-labelledby="layout-title" data-testid="layout-editor" @close="editing=false">
      <header class="row">
        <h2 id="layout-title">{{t('editHome')}}</h2>
        <button :aria-label="t('close')" @click="dialog?.close()"><X/></button>
      </header>
      <label class="row"><input type="checkbox" :checked="clips" @change="toggleClips"/> {{t('cinemaTools.preview')}}</label>
      <label class="row"><input type="checkbox" :checked="remote" @change="toggleRemote"/> {{t('cinemaTools.network')}}</label>
      <small id="reorder-hint">{{t('reorderHint')}}</small>
      <ReorderGroup v-if="editing" axis="y" layout-scroll class="layout-rows" :values="layout.order" @update:values="reorder">
        <ReorderItem v-for="name in layout.order" :key="name" :value="name" :data-testid="'shelf-'+name"
          aria-describedby="reorder-hint" :aria-label="t(name)" :drag-momentum="false" :transition="{duration:0.18}"
          :while-drag="{backgroundColor:'#424247',boxShadow:'0 6px 18px #0005'}" class="layout-item">
          <GripVertical aria-hidden="true"/>
          <span class="cut spacer">{{t(name)}}</span>
          <button :aria-label="t(name)" :aria-pressed="!layout.hidden.includes(name)" :data-testid="'toggle-'+name"
            :disabled="!layout.hidden.includes(name) && layout.hidden.length===layout.order.length-1" @pointerdown.stop @click="toggle(name)">
            <EyeOff v-if="layout.hidden.includes(name)"/><Eye v-else/>
          </button>
        </ReorderItem>
      </ReorderGroup>
      <div v-if="posterSize && !props.settings" class="layout-size">
        <span>{{t('posterSize')}}</span>
        <div class="poster-sizing" role="group" :aria-label="t('posterSize')">
          <button v-for="(size,index) in posterSizes" :key="size" :data-testid="'poster-'+size" :aria-label="t('posterSizes.'+size)"
            :aria-pressed="size===posterSize" @click="posterSize=size">
            <span aria-hidden="true" :style="{gridTemplateColumns:'repeat('+(4-index)+', 1fr)'}"><i v-for="cell in (4-index)**2" :key="cell"/></span>
          </button>
        </div>
      </div>
      <button class="reset" data-testid="reset-layout" @click="layout=homeLayout(props.unified)"><RotateCcw/>{{t('restoreLayout')}}</button>
    </dialog>
  </Teleport>
</template>

<style scoped>
.home-layout { width: min(380px,80vw); padding: 18px; background: var(--menu) }
.home-layout h2 { font-size: 17px; margin-left: 6px }
.home-layout small { margin-left: 6px }
.layout-rows { max-height: min(46vh,340px); overflow-y: auto; overscroll-behavior: contain; margin: 12px 0; padding: 3px }
.layout-item { position: relative; display: flex; align-items: center; gap: 10px; padding: 5px 6px 5px 12px; margin-bottom: 4px; border-radius: 11px; font-size: 14px; background: #ffffff08; cursor: grab; touch-action: none }
.layout-item:active { cursor: grabbing }
.layout-item:hover { background: #ffffff10 }
.layout-item>svg,.layout-item:has([aria-pressed=false]) { color: var(--muted) }
.home-layout :is(header,.layout-item) button { padding: 8px; background: transparent }
.home-layout :is(header,.layout-item) button:hover:not(:disabled) { background: #ffffff12 }
.layout-size { display: flex; align-items: center; justify-content: space-between; gap: 10px; margin-bottom: 12px; padding: 0 6px; font-size: 13px; color: #fffb }
.home-layout .reset { width: 100%; min-height: 41px; font-size: 14px; font-weight: 600; background: #ffffff15; box-shadow: var(--rim); border-radius: 12px }
.home-layout .reset:hover { background: #ffffff21 }
.reset svg { width: 16px }
</style>
