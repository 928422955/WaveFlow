<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { CircleAlert, CloudOff, RefreshCw } from 'lucide-vue-next'
import ChoiceMenu from '@/components/ChoiceMenu.vue'
import type { Version } from '@/shared/media/domain'

const props=defineProps<{failure:string;mini:boolean;needsLogin:boolean;alternatives:Version[]}>()
const emit=defineEmits<{renew:[];retry:[];leave:[];select:[version:string]}>()
const {t}=useI18n()
const networkFailure=computed(()=>['error.network','error.server'].includes(props.failure))
</script>

<template>
  <section class="playback-issue" data-testid="playback-issue" role="alert">
    <CloudOff v-if="networkFailure"/><CircleAlert v-else/>
    <h2>{{networkFailure?t('streamOffline'):t(failure)}}</h2>
    <p v-if="networkFailure && !mini">{{t('streamOfflineHelp')}}</p>
    <div class="row">
      <button v-if="needsLogin" class="primary" data-testid="playback-login" @click="emit('renew')"><RefreshCw/>{{t('reconnect')}}</button>
      <template v-else-if="failure==='cinemaTools.unavailableVersion' && alternatives.length">
        <button v-if="alternatives.length===1" class="primary" data-testid="play-alternative" @click="emit('select',alternatives[0].id)">{{t('cinemaTools.playVersion',{title:alternatives[0].title})}}</button>
        <ChoiceMenu v-else test-id="play-alternative" :label="t('version')" :options="alternatives.map(entry=>({value:entry.id,label:entry.title}))" @update:model-value="emit('select',$event)"/>
      </template>
      <button v-else class="primary" @click="emit('retry')"><RefreshCw/>{{t('retry')}}</button>
      <button class="glass" @click="emit('leave')">{{t('back')}}</button>
    </div>
  </section>
</template>
