<script setup lang="ts">
import { ContextMenuContent, ContextMenuItem, ContextMenuPortal, ContextMenuRoot, ContextMenuTrigger, TabsContent } from 'reka-ui'
import { Settings, Check, SlidersHorizontal, FilePlus2, Search, Trash2 } from 'lucide-vue-next'
import { computed, ref } from 'vue'
import SubtitleFormatMenu from '@/features/subtitles/components/SubtitleFormatMenu.vue'
import { subtitleFormat } from '@/shared/media/domain'
import { usePlaybackUi } from '../composables/playbackContext'

const ui=usePlaybackUi('subtitle')
const {
  subtitles,displayedSub,chooseSubtitle,t,subtitleEntries,removeSubtitle,matching,checkingSource,
  sourceError,serverSubs,applying,mountedSubs,applySource,trackLabel,online,attach,styling,editingDefaults
}=ui
const filter=ref('all')
const localRows=computed(()=>subtitleEntries.value.map(row=>({...row,kind:subtitleFormat(row.track.title,row.track.codec)})))
const serverRows=computed(()=>serverSubs.value.map((track,index)=>({track,index,kind:subtitleFormat(track.title,track.format)})))
const mixed=computed(()=>new Set([...localRows.value,...serverRows.value].map(row=>row.kind)).size>1)
const filteredTracks=computed(()=>localRows.value.filter(row=>filter.value==='all' || row.kind===filter.value))
const filteredSources=computed(()=>serverRows.value.filter(row=>filter.value==='all' || row.kind===filter.value))
</script>

<template>
  <TabsContent value="subtitle" class="track-entries">
    <div v-if="mixed || filter!=='all'" class="row sub-filter">
      <small class="spacer">{{t('subFormat')}}</small>
      <SubtitleFormatMenu v-model="filter" test-id="track-format"/>
    </div>
    <div :key="filter" class="track-scroll">
    <button v-if="subtitles.length" data-testid="subtitle-0" :aria-pressed="!displayedSub" @click="chooseSubtitle(0)"><span class="spacer">{{t('off')}}</span><Check v-if="!displayedSub"/></button>
    <ContextMenuRoot v-for="{track,title,format} in filteredTracks" :key="track.id">
      <ContextMenuTrigger as-child :disabled="!track.external">
        <button :data-testid="'subtitle-'+track.id" :aria-pressed="displayedSub===track.id" @contextmenu="track.external && $event.stopPropagation()" @click="chooseSubtitle(track.id)">
          <span class="cut spacer">{{title||t('subtitle')+' '+track.id}}</span>
          <small v-if="track.forced">{{t('forcedSub')}}</small>
          <small v-else-if="format">{{format}}</small>
          <Check v-if="displayedSub===track.id"/>
        </button>
      </ContextMenuTrigger>
      <ContextMenuPortal v-if="track.external">
        <ContextMenuContent class="play-menu branch" :collision-padding="12" @contextmenu.prevent>
          <ContextMenuItem class="play-command" data-testid="remove-subtitle" @select="removeSubtitle(track.id)">
            <Trash2/>{{t('removeSubtitle')}}
          </ContextMenuItem>
        </ContextMenuContent>
      </ContextMenuPortal>
    </ContextMenuRoot>
    <small v-if="matching">{{t('matchingSubs')}}</small>
    <small v-if="checkingSource">{{t('loading')}}</small>
    <small v-if="sourceError">{{t('subtitleUnavailable')}}</small>
    <small v-if="!subtitles.length && !serverSubs.length && !matching && !checkingSource && !sourceError">{{t('noTracks')}}</small>
    <small v-if="filter!=='all' && !filteredTracks.length && !filteredSources.length && !checkingSource" role="status">{{t('noFormat',{format:filter.toUpperCase()})}}</small>
    <button v-for="{track,index} in filteredSources" :key="'source:'+index" :data-testid="'server-subs-'+index" :disabled="applying" :aria-pressed="mountedSubs[index]===displayedSub" @click="applySource(index)">
      <span class="cut spacer">{{trackLabel(track,t('subtitle')+' '+(index+1))}}</span><small>{{t('sourceSubtitles')}}</small><Check v-if="mountedSubs[index]===displayedSub"/>
    </button>
    </div>
    <div class="track-actions">
      <button data-testid="find-subs" :data-tip="t('subNotice')" @click="online=true"><Search/>{{t('findSubs')}}</button>
      <button data-testid="sub-file" :aria-label="t('subFile')" @click="attach"><FilePlus2/></button>
      <button data-testid="sub-style" :aria-label="t('subStyle')" @click="styling=true"><SlidersHorizontal/></button>
      <button data-testid="playback-defaults" :aria-label="t('playbackDefaults')" @click="editingDefaults=true"><Settings/></button>
    </div>
  </TabsContent>
</template>
