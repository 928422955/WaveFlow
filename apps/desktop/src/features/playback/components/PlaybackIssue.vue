<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { CircleAlert, CloudOff, RefreshCw } from 'lucide-vue-next'

const props=defineProps<{failure:string;mini:boolean;needsLogin:boolean}>()
const emit=defineEmits<{renew:[];retry:[];leave:[]}>()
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
      <button v-else class="primary" @click="emit('retry')"><RefreshCw/>{{t('retry')}}</button>
      <button class="glass" @click="emit('leave')">{{t('back')}}</button>
    </div>
  </section>
</template>
