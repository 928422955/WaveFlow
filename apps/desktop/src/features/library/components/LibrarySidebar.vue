<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import { Bell, ChevronDown, ChevronRight, CloudOff, FolderOpen, HardDrive, Layers, Plus, RefreshCw, Server, Settings, Trash2, X } from 'lucide-vue-next'
import LibraryNav from './LibraryNav.vue'
import { isMediaServer } from '@/shared/media/domain'
import { sourceProtocol } from '@/features/sources/model/sharedFolder'
import { icons } from '@/features/sources/model/sourceIcons'
import { useDesktopPart } from '@/desktop/context'

const {t}=useI18n()
const sidebar=useDesktopPart('sidebar')
const {
  active,sources,sectionName,isCatalog,loading,scanning,search,openSection,filterLibrary,finder,
  needsLogin,unavailable,showEditor,disconnected,retrying,refreshSource,seasonReport,seasonStatus,
  stopChecking,menu,leaveSourceMenu,unified,selectSource,requestRemoval,pickFile,canCheckSeasons,
  checkNow,toggleSettings
}=sidebar
</script>

<template>
  <LibraryNav v-slot="{compact}" :empty="!active" :multiple="sources.length>1" :section="sectionName" :catalog="isCatalog" :busy="loading || scanning" :search="search"
    :folders="isMediaServer(active?.kind)" @open="openSection" @filter="filterLibrary" @find="finder?.show(search)">
    <button v-if="active && needsLogin && !unavailable" class="offline-chip" data-testid="reconnect-alert" @click="showEditor(active)">
      <span></span>{{t('loginRequired')}}<ChevronRight/>
    </button>
    <button v-if="active && disconnected" class="offline-chip" data-testid="offline-source" :disabled="retrying || loading || scanning" :title="t('trySource')" @click="refreshSource(active)">
      <span></span>{{t(retrying?'connecting':'offline')}}<RefreshCw :class="{rotating:retrying}"/>
    </button>
    <button v-if="seasonReport" class="offline-chip" data-testid="season-status" :aria-label="t(seasonReport.busy?'cancel':'close')" :data-tip="seasonStatus" @click="stopChecking">
      <span></span><strong class="cut" role="status">{{seasonStatus}}</strong><X/>
    </button>
    <div class="row source-dock">
    <details v-if="active" ref="menu" class="source-menu" @focusout="leaveSourceMenu">
      <summary data-testid="source-menu" :aria-label="compact?(unified?t('unified'):active.name):undefined"><Layers v-if="unified"/><CloudOff v-else-if="disconnected" :aria-label="t('offline')"/><HardDrive v-else/><span v-if="!compact" class="cut">{{unified?t('unified'):active.name}}</span><ChevronDown v-if="!compact"/></summary>
      <div class="popover">
        <small>{{t('sources')}}</small>
        <div v-for="source in sources" :key="source.id" class="source-entry">
          <button data-testid="source" :aria-current="!unified && source.id===active.id?'true':undefined" :title="source.name" @click="selectSource(source)">
            <component :is="icons[sourceProtocol(source)]"/><span class="cut spacer">{{source.name}}</span>
          </button>
          <button class="remove-source" data-testid="remove" :aria-label="t('remove')+' · '+source.name" @click="requestRemoval(source)"><Trash2/></button>
        </div>
        <hr/>
        <button @click="pickFile"><FolderOpen/>{{t('open')}}</button>
        <button v-if="!unified && isMediaServer(active.kind)" data-testid="reconnect" @click="showEditor(active)"><Server/>{{t('reconnect')}}</button>
        <button v-if="canCheckSeasons" data-testid="check-seasons" :disabled="loading || retrying || seasonReport?.busy" @click="menu && (menu.open=false);checkNow(active)"><Bell/>{{t('checkSeasons')}}</button>
        <button data-testid="refresh" :disabled="scanning || loading || retrying" @click="refreshSource(active)"><RefreshCw/>{{t('refresh')}}</button>
      </div>
    </details>
    <button v-if="active" class="add" data-testid="add" :aria-label="t('add')" @click="showEditor()"><Plus/></button>
    <button :ref="sidebar.settingsTrigger" class="sidebar-settings" data-testid="settings" :aria-label="t('settings.title')" data-key="Ctrl + ," @click="toggleSettings(true)"><Settings/><span v-if="!active && !compact">{{t('settings.title')}}</span></button>
    </div>
  </LibraryNav>
</template>
