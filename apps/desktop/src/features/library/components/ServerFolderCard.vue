<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { RefreshCw, RotateCcw, Tv } from 'lucide-vue-next'
import { ContextMenuContent, ContextMenuItem, ContextMenuPortal, ContextMenuRoot, ContextMenuTrigger } from 'reka-ui'
import { useDesktopPart } from '@/desktop/context'
import type { Card } from '@/shared/media/domain'
import PosterCard from './PosterCard.vue'

const props=defineProps<{item:Card;shape:string;label:string;current:boolean}>()
const {t}=useI18n()
const {links,status,editing,manual,inspect,save}=useDesktopPart('folders')
const {disconnected}=useDesktopPart('library')
const link=computed(()=>links.get(props.item.key))
const state=computed(()=>status.get(props.item.key))
</script>

<template>
  <ContextMenuRoot>
    <ContextMenuTrigger as-child>
      <PosterCard v-bind="props" folder-view>
        <small v-if="link" data-testid="folder-link">{{link.show.name}} · {{t('seasonNumber',{number:link.season})}}</small>
        <small v-if="state==='failed'" data-testid="folder-scan-error">{{t('folderScanError')}}</small>
        <small v-else-if="state==='unknown'">{{t('folderUnknown')}}</small>
        <small v-else-if="state==='busy'">{{t('loading')}}</small>
      </PosterCard>
    </ContextMenuTrigger>
    <ContextMenuPortal>
      <ContextMenuContent class="folder-menu" :collision-padding="12" @contextmenu.prevent>
        <ContextMenuItem class="choice-entry" data-testid="folder-match" @select="editing=item">
          <Tv/>{{t(link?'folderCorrect':'folderMatch')}}
        </ContextMenuItem>
        <ContextMenuItem v-if="manual(item)" class="choice-entry" data-testid="folder-reset" @select="save(item)">
          <RotateCcw/>{{t('folderReset')}}
        </ContextMenuItem>
        <ContextMenuItem v-else class="choice-entry" data-testid="folder-rescan" :disabled="state==='busy' || disconnected" @select="inspect(item,true)">
          <RefreshCw/>{{t('folderRescan')}}
        </ContextMenuItem>
      </ContextMenuContent>
    </ContextMenuPortal>
  </ContextMenuRoot>
</template>

<style scoped>
.folder-menu { min-width: 154px; padding: 5px; background: var(--menu); border-radius: 14px; box-shadow: var(--lift); z-index: 20 }
.choice-entry { justify-content: flex-start; gap: 10px }
.choice-entry[data-highlighted] { background: #ffffff17 }
.choice-entry[data-disabled] { opacity: .45 }
</style>
