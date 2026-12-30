<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import { computed } from 'vue'
import { ChevronRight, Trash2 } from 'lucide-vue-next'
import { isMediaServer, sourceLocation, type Source } from '@/shared/media/domain'
import { sourceProtocol } from '../model/sharedFolder'
import { icons } from '../model/sourceIcons'
import { useDesktopPart } from '@/desktop/context'

const {t}=useI18n()
const {
  managedId,active,sources,unified,supportsRefresh,preference,showEditor,canIndex,scanning,showMetadata,
  requestRemoval,failure,editor
}=useDesktopPart('sourcePreferences')

const expandedSource=computed(()=>managedId.value??active.value?.id??sources.value[0]?.id)
const sourceGroups=computed(()=>[
  {key:'servers',items:sources.value.filter(source=>isMediaServer(source.kind) || source.kind==='dlna')},
  {key:'network',items:sources.value.filter(source=>['dav','http','smb'].includes(sourceProtocol(source)))},
  {key:'local',items:sources.value.filter(source=>sourceProtocol(source)==='local')}
].filter(group=>group.items.length))

/** 同名协议不重复显示，网络地址仅用主机区分不同服务器。 */
function sourceSubtitle(source:Source) {
  const protocol=sourceProtocol(source)
  const kind=t(protocol==='local'?'folders':protocol==='http'?'urlSource':protocol)
  return [kind,sourceLocation(source)].filter(label=>label && label.toLowerCase()!==source.name.toLowerCase()).join(' · ')
}
</script>

<template>
  <small v-if="!sources.length">{{t('sourceGroups.empty')}}</small>
  <section v-for="group in sourceGroups" :key="group.key" class="source-group" :data-testid="'source-group-'+group.key">
    <h2>{{t('sourceGroups.'+group.key)}} <span>{{group.items.length}}</span></h2>
    <article v-for="source in group.items" :key="source.id" class="source-card" data-testid="source-card">
      <button class="source-link" data-testid="manage-source" :aria-expanded="expandedSource===source.id" @click="managedId=expandedSource===source.id?'':source.id">
        <component :is="icons[sourceProtocol(source)]" class="source-kind"/>
        <span class="cut spacer"><strong>{{source.name}}</strong><small class="cut">{{sourceSubtitle(source)}}</small></span>
        <span v-if="source.id===active?.id && !unified" class="source-current">{{t('sourceGroups.current')}}</span>
        <ChevronRight/>
      </button>
      <div v-if="expandedSource===source.id" class="source-options">
        <label v-if="supportsRefresh(source)" class="pref auth-choice">
          <span>{{t(isMediaServer(source.kind)?'autoSeasons':'autoLibrary')}}<small>{{t(isMediaServer(source.kind)?'autoSeasonsHint':'autoLibraryHint')}}</small></span>
          <input :checked="preference(source.id)" type="checkbox" role="switch" data-testid="auto-library" @change="preference(source.id,($event.target as HTMLInputElement).checked)"/>
        </label>
        <div class="row source-actions">
          <button v-if="isMediaServer(source.kind)" @click="showEditor(source)">{{t('reconnect')}}</button>
          <button v-if="source.id===active?.id && canIndex && !unified" :disabled="scanning" data-testid="metadata" @click="showMetadata(source)">{{t('metadata')}}<ChevronRight/></button>
          <button class="danger" data-testid="settings-remove" @click="requestRemoval(source)"><Trash2/>{{t('remove')}}</button>
        </div>
      </div>
    </article>
  </section>
  <small v-if="failure && !editor?.open" class="error" role="alert">{{t(failure)}}</small>
</template>
