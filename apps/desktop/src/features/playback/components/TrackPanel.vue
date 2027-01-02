<script setup lang="ts">
import PlaybackDefaults from './PlaybackDefaults.vue'
import { TabsRoot, TabsList, TabsTrigger, TabsIndicator } from 'reka-ui'
import OnlineSubtitles from '@/features/subtitles/components/OnlineSubtitles.vue'
import SubtitleTranscript from '@/features/subtitles/components/SubtitleTranscript.vue'
import { Captions, X } from 'lucide-vue-next'
import AudioPanel from './AudioPanel.vue'
import SubtitlePanel from './SubtitlePanel.vue'
import SubtitleStylePanel from './SubtitleStylePanel.vue'
import { usePlaybackUi } from '../composables/playbackContext'

const ui=usePlaybackUi('track')
const {
  online,playbackId,state,subtitleItem,currentPosition,subtitleVersion,preferredSub,panel,chooseExternal,
  dialogue,primarySubtitle,selectedSub,syncAnchor,notice,t,seek,adjustDelay,styling,editingDefaults,
  editScope,scopeOptions,preferenceRows,configure,tab,adjustmentFailed
}=ui
</script>

<template>
  <aside class="track-panel track-dialog" :class="{'online-panel':online}" data-testid="track-panel" @contextmenu="!($event.target as Element).closest('input') && $event.preventDefault()">
      <OnlineSubtitles v-if="online && playbackId && state?.loaded" :ref="ui.onlinePanel" :key="playbackId" :generation="playbackId" :item="subtitleItem" :duration="state.duration" :position="currentPosition" :profile="subtitleVersion" :preferred="preferredSub" @back="online=false" @close="panel=undefined" @applied="chooseExternal"/>
    <SubtitleTranscript v-else-if="dialogue && primarySubtitle?.external && state" :key="playbackId+':'+selectedSub" :track="selectedSub"
      :generation="playbackId" :position="currentPosition" :delay="state.subDelay" :language="primarySubtitle.lang || preferredSub"
      :playback="state"
      v-model:anchor="syncAnchor" :calibrated="primarySubtitle.calibrated" @feedback="notice?.show(Captions,t($event))"
      @back="dialogue=false" @close="panel=undefined" @seek="seek($event,t('dialogue'),'point')" @delay="adjustDelay"/>
    <SubtitleStylePanel v-else-if="styling"/>
    <PlaybackDefaults v-else-if="editingDefaults" v-model:scope="editScope" :options="scopeOptions"
      :rows="preferenceRows" @configure="configure" @back="editingDefaults=false" @close="panel=undefined"/>
    <TabsRoot v-else v-model="tab" class="track-root">
      <div class="panel-head">
        <TabsList class="track-tabs" :aria-label="t('trackSettings')">
          <TabsIndicator class="indicator"/>
          <TabsTrigger value="audio" data-testid="audio-tab">{{t('audio')}}</TabsTrigger>
          <TabsTrigger value="subtitle" data-testid="subtitle-tab">{{t('subtitle')}}</TabsTrigger>
        </TabsList>
        <button :aria-label="t('close')" @click="panel=undefined"><X/></button>
      </div>
      <AudioPanel/>
      <SubtitlePanel/>
    </TabsRoot>
    <small v-if="adjustmentFailed" role="status">{{t('adjustError')}}</small>
  </aside>
</template>
