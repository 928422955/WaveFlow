<script setup lang="ts">
import { ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { Bookmark, ChevronDown, CirclePlay, EyeOff, Film, History, Layers, MonitorPlay, Play, Search, Server, Star, Tv, Video } from 'lucide-vue-next'

defineProps<{section:string,search:string,catalog:boolean,busy:boolean,empty?:boolean,multiple:boolean}>()
const emit=defineEmits<{open:[label:string],filter:[term:string],find:[]}>()
const {t}=useI18n()
const folded=ref<string[]>([])
const summary=[
  {key:'movies',icon:Film},{key:'shows',icon:Tv},{key:'favorites',icon:Bookmark}
]
const groups=[
  {key:'home',icon:Play,entries:[
    {key:'unwatched',icon:EyeOff},{key:'topRated',icon:Star},
    {key:'continueWatching',icon:History},{key:'genres',icon:Layers}
  ]},
  {key:'catalog',icon:Server,entries:[
    {key:'movies',icon:Film},{key:'shows',icon:Tv},
    {key:'favorites',icon:Bookmark},{key:'recentlyFinished',icon:CirclePlay}
  ]}
]
const files=[
  {key:'home',icon:Video},{key:'continueWatching',icon:MonitorPlay},
  {key:'favorites',icon:Bookmark},{key:'recentlyFinished',icon:History}
]

/** 组标题负责导航，独立展开按钮不会改变内容或历史。 */
function fold(key:string) {
  folded.value=folded.value.includes(key)?folded.value.filter(label=>label!==key):[...folded.value,key]
}
</script>

<template>
  <aside class="library-nav" data-testid="sidebar">
    <section v-if="empty" class="summary">
      <h2>{{t('library')}}</h2>
      <dl>
        <div v-for="entry in summary" :key="entry.key" class="row">
          <dt class="row"><component :is="entry.icon" aria-hidden="true"/>{{t(entry.key)}}</dt>
          <dd>0</dd>
        </div>
      </dl>
    </section>
    <div v-else class="row find">
      <button data-testid="find-all" :data-tip="t('findAll')+' · Ctrl+K'" :aria-label="t('findAll')" @click="emit('find')"><Search/></button>
      <input type="search" data-testid="search" :value="search" :aria-label="t('filter')" :placeholder="t('search')"
        @input="emit('filter',($event.target as HTMLInputElement).value)" @keydown.enter="!$event.isComposing && emit('find')"/>
    </div>
    <nav v-if="!empty" :aria-label="t('library')">
      <button v-if="multiple" data-testid="tab-unified" :aria-current="section==='unified'?'page':undefined" :disabled="busy" @click="emit('open','unified')">
        <Layers/>{{t('unified')}}
      </button>
      <template v-if="catalog">
        <section v-for="group in groups" :key="group.key">
          <div class="row group" :class="{current:section===group.key}">
            <button :data-testid="'tab-'+group.key" :aria-current="section===group.key?'page':undefined" :disabled="busy && group.key!=='home'" @click="emit('open',group.key)">
              <component :is="group.icon"/>{{t(group.key)}}
            </button>
            <button class="fold" :aria-label="t(group.key)" :aria-expanded="!folded.includes(group.key)" @click="fold(group.key)"><ChevronDown/></button>
          </div>
          <div class="children" :class="{folded:folded.includes(group.key)}" :inert="folded.includes(group.key)">
            <div>
              <button v-for="entry in group.entries" :key="entry.key" :data-testid="'tab-'+entry.key"
                :aria-current="section===entry.key?'page':undefined" :disabled="busy && !files.some(item=>item.key===entry.key)" @click="emit('open',entry.key)">
                <component :is="entry.icon"/><span class="cut">{{t(entry.key==='movies'?'allMovies':entry.key==='shows'?'allShows':entry.key)}}</span>
              </button>
            </div>
          </div>
        </section>
      </template>
      <button v-for="entry in catalog?[]:files" :key="entry.key" :data-testid="'tab-'+entry.key"
        :aria-current="section===entry.key?'page':undefined" @click="emit('open',entry.key)">
        <component :is="entry.icon"/>{{t(entry.key)}}
      </button>
    </nav>
    <slot/>
  </aside>
</template>

<style scoped>
.library-nav { flex: 0 0 clamp(191px,calc(21.25vw - 6px),288px); display: flex; flex-direction: column; position: relative; z-index: 4; margin: 6px 0 6px 6px; padding-top: clamp(16px,calc(15vh - 68px),52px); border-radius: 19px; background: linear-gradient(155deg,#282731,#242429 54%,#20252c); box-shadow: inset 0 0 0 1px var(--line); font-size: 14px; overflow-wrap: anywhere }
.summary { flex: 1; padding: 0 26px; color: var(--muted); overflow-y: auto }
.summary h2 { font-size: 13px; font-weight: 600; color: #d4d3da }
.summary dl { margin: 10px 0 }
.summary dl>div { justify-content: space-between; min-height: 37px }
.summary svg { width: 17px; height: 17px; stroke-width: 1.7 }
.summary dd { margin: 0; font-size: 13px }
.find { margin: 0 15px 17px; background: #0002; box-shadow: inset 0 0 0 1px #ffffff20; height: 35px; border-radius: 20px; gap: 0 }
.find:focus-within { box-shadow: inset 0 0 0 1.5px var(--accent) }
.find button { background: transparent; padding: 9px; color: var(--muted) }
.find button:hover { color: white }
.find svg { width: 16px; height: 16px }
.find input { flex: 1; min-width: 0; border: none; background: transparent; padding: 0 12px 0 0; outline: none; font-size: 13px }
.find input::placeholder { color: #aaa9b3 }
nav { flex: 1; padding: 2px 14px 12px; overflow-y: auto; scrollbar-width: thin; scrollbar-color: #ffffff24 transparent }
nav section+section { margin-top: 4px }
nav button { background: transparent; justify-content: flex-start; gap: 9px; padding: 7px 12px; height: 37px; width: 100%; border-radius: 7px; font-weight: 450; transition-property: color,scale }
nav button:focus-visible { outline-offset: -2px }
nav button:not(:disabled):hover { background: transparent }
nav>button:not(:disabled):hover,.children button:not(:disabled):hover,.group:hover { background: #ffffff0d }
nav svg { color: var(--orange); stroke-width: 1.7; width: 18px; height: 18px }
.group { border-radius: 7px; gap: 0 }
.group>button:first-child { flex: 1 }
.group,nav button { position: relative }
nav:not(:has(button:enabled:hover)) :is(.group.current,.children button[aria-current=page]),
nav:not(:has(button:enabled:hover))>button[aria-current=page] { background: #ffffff18 }
nav:has(button:enabled:hover) [aria-current=page] { color: var(--accent) }
.group .fold { width: 31px; padding: 7px }
.fold svg { width: 13px; color: #ffffff78; transition: transform .2s var(--ease) }
.fold[aria-expanded=false] svg { transform: rotate(-90deg) }
.children { display: grid; grid-template-rows: 1fr; transition: grid-template-rows .2s var(--ease),opacity .16s }
.children.folded { grid-template-rows: 0fr; opacity: 0 }
.children>div { overflow: hidden }
.children button { padding-left: 30px }
</style>
