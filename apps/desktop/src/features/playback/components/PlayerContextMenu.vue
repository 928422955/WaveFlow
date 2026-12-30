<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import type { Shortcuts } from '@/features/settings/model/shortcuts'
import { ArrowLeft, AudioLines, Captions, ChartNoAxesColumn, Check, ChevronRight, Gauge, ListVideo, Maximize, Minimize, Pause, Play, Ratio, SlidersHorizontal, Volume2, VolumeX } from 'lucide-vue-next'
import { ContextMenuContent, ContextMenuItem, ContextMenuPortal, ContextMenuRadioGroup, ContextMenuRadioItem, ContextMenuRoot, ContextMenuSeparator, ContextMenuSub, ContextMenuSubContent, ContextMenuSubTrigger, ContextMenuTrigger } from 'reka-ui'

type Group='speed'|'picture'|'audio'|'subtitle'
interface Choice {value:string;label:string;disabled?:boolean}
interface Options {current:string;choices:Choice[]}
const props=defineProps<{
  open:boolean;ready:boolean;paused:boolean;muted:boolean;full:boolean;hasContents:boolean
  options?:Record<Group,Options>
  shortcuts:Shortcuts
}>()
const emit=defineEmits<{
  'update:open':[open:boolean];toggle:[];fullscreen:[];mute:[];leave:[]
  select:[group:Group,value:string];panel:[name:Exclude<Group,'speed'>|'contents'|'stats']
}>()
const {t}=useI18n()
const icons={speed:Gauge,picture:Ratio,audio:AudioLines,subtitle:Captions}
const groups=computed(()=>Object.entries(props.options??{}).map(([key,group])=>({
  key:key as Group,
  ...group,
  summary:group.choices.find(item=>item.value===group.current)?.label
})))

/** 指针直接跳入向左翻转的子菜单时，不让父项先失焦并卸载目标。 */
function keepBranch(event:PointerEvent) {
  if (event.relatedTarget instanceof Element && event.relatedTarget.closest('.play-menu.branch')) {
    event.stopImmediatePropagation()
  }
}
</script>

<template>
  <ContextMenuRoot :open="open" @update:open="emit('update:open',$event)">
    <ContextMenuTrigger as-child><slot/></ContextMenuTrigger>
    <ContextMenuPortal>
      <ContextMenuContent class="play-menu" data-testid="player-menu" :collision-padding="12" :aria-label="t('playMenu')" @contextmenu.prevent>
        <ContextMenuItem class="play-command" data-testid="ctx-toggle" :disabled="!ready" @select="emit('toggle')">
          <Play v-if="paused"/><Pause v-else/><span>{{t(paused?'playing':'pause')}}</span><kbd>{{t('spaceKey')}}</kbd>
        </ContextMenuItem>
        <ContextMenuItem class="play-command" data-testid="ctx-full" @select="emit('fullscreen')">
          <Minimize v-if="full"/><Maximize v-else/><span>{{t(full?'exitFull':'fullscreen')}}</span><kbd>{{shortcuts.fullscreen}}</kbd>
        </ContextMenuItem>
        <ContextMenuSeparator class="play-divider"/>
        <ContextMenuSub v-for="group in groups" :key="group.key">
          <ContextMenuSubTrigger class="play-command" @pointerleave.capture="keepBranch" :data-testid="'ctx-'+group.key" :disabled="!ready">
            <component :is="icons[group.key]"/><span>{{t(group.key)}}</span>
            <small class="cut">{{group.summary}}</small><ChevronRight class="play-chevron"/>
          </ContextMenuSubTrigger>
          <ContextMenuPortal>
            <ContextMenuSubContent class="play-menu branch" :data-testid="'ctx-menu-'+group.key" :collision-padding="12" :side-offset="5" :align-offset="-6" @contextmenu.prevent>
              <ContextMenuRadioGroup v-if="group.choices.length" class="play-choices" :model-value="group.current" :aria-label="t(group.key)">
                <ContextMenuRadioItem v-for="choice in group.choices" :key="choice.value" :value="choice.value" :disabled="choice.disabled"
                  class="play-command" :data-testid="'ctx-'+group.key+'-'+choice.value" :title="choice.label" @select="emit('select',group.key,choice.value)">
                  <Check v-if="group.current===choice.value"/><span class="cut">{{choice.label}}</span>
                </ContextMenuRadioItem>
              </ContextMenuRadioGroup>
              <template v-if="group.key!=='speed'">
                <ContextMenuSeparator v-if="group.choices.length" class="play-divider"/>
                <ContextMenuItem v-if="group.key==='audio'" class="play-command" data-testid="ctx-mute" @select="emit('mute')">
                  <Volume2 v-if="muted"/><VolumeX v-else/><span>{{t(muted?'unmute':'mute')}}</span><kbd>{{shortcuts.mute}}</kbd>
                </ContextMenuItem>
                <ContextMenuItem class="play-command" :data-testid="'ctx-settings-'+group.key" @select="emit('panel',group.key)">
                  <SlidersHorizontal/><span>{{t(group.key+'Settings')}}</span>
                  <kbd v-if="group.key==='subtitle'">{{shortcuts.trackSettings}}</kbd>
                  <kbd v-if="group.key==='picture'">{{shortcuts.picturePanel}}</kbd>
                </ContextMenuItem>
              </template>
            </ContextMenuSubContent>
          </ContextMenuPortal>
        </ContextMenuSub>
        <ContextMenuSeparator class="play-divider"/>
        <ContextMenuItem v-if="hasContents" class="play-command" data-testid="ctx-contents" @select="emit('panel','contents')">
          <ListVideo/><span>{{t('contents')}}</span><kbd>{{shortcuts.contents}}</kbd>
        </ContextMenuItem>
        <ContextMenuItem class="play-command" data-testid="ctx-stats" :disabled="!ready" @select="emit('panel','stats')">
          <ChartNoAxesColumn/><span>{{t('stats')}}</span><kbd>{{shortcuts.stats}}</kbd>
        </ContextMenuItem>
        <ContextMenuSeparator class="play-divider"/>
        <ContextMenuItem class="play-command" data-testid="ctx-back" @select="emit('leave')">
          <ArrowLeft/><span>{{t('back')}}</span>
        </ContextMenuItem>
      </ContextMenuContent>
    </ContextMenuPortal>
  </ContextMenuRoot>
</template>

<style>
.play-menu {
  background: var(--menu);
  color: #faf9f7;
  padding: 6px;
  width: 224px;
  border-radius: 15px;
  box-shadow: var(--lift);
  font-size: 14px;
  z-index: 60;
  max-height: calc(var(--reka-context-menu-content-available-height) - 12px);
  overflow-y: auto;
  overscroll-behavior: contain;
  transform-origin: var(--reka-context-menu-content-transform-origin);
  animation: play-menu-in .15s var(--settle);
}
.play-menu.branch { width: max-content; min-width: 156px; max-width: min(320px,38vw) }
.play-choices { overflow-y: auto; max-height: min(312px,50dvh); overscroll-behavior: contain }
.play-command {
  display: grid;
  grid-template-columns: 17px minmax(0,1fr) auto auto;
  align-items: center;
  gap: 7px;
  padding: 0 10px;
  min-height: 33px;
  cursor: default;
  border-radius: 9px;
  white-space: nowrap;
  transition: background-color .1s;
}
.play-command>span { grid-column: 2 }
.play-command svg { width: 16px; height: 16px; stroke-width: 1.7 }
.play-command .play-chevron { width: 13px; opacity: .75 }
.play-command :is(small,kbd) { font: inherit; font-size: 12px; color: #ffffffa6; max-width: 100px; font-variant-numeric: tabular-nums }
.play-command[data-highlighted],.play-command[data-state=open] { background: #ffffff19; outline: none }
.play-command[data-disabled] { opacity: .4 }
.play-command[data-state=checked] { color: var(--accent) }
.play-divider { height: 1px; background: var(--line); margin: 5px 9px }
@keyframes play-menu-in { from { opacity: 0; transform: scale(.965) } }
</style>
