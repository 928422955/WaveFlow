<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import { useDesktopPart } from '@/desktop/context'
import LibraryDialog from './LibraryDialog.vue'
import FolderMatchDialog from './FolderMatchDialog.vue'

const {t}=useI18n()
const {
  correction,correcting,editing,editName,editYear,editError,saveCorrection,erase,eraseHistory,
  davScan,active,startDav,metadata,metadataKey,metadataEnabled,metadataProvider,metadataError,
  configureMetadata,scanning,metadataSaving,metadataSource,removal,removing,removalTarget,remove
}=useDesktopPart('dialogs')
</script>

<template>
  <FolderMatchDialog/>
  <LibraryDialog ref="correction" @cancel="correcting && $event.preventDefault()">
    <h2>{{t('correctTitle')}}</h2>
    <p class="cut">{{editing?.item.name}}</p>
    <form @submit.prevent="saveCorrection()">
      <fieldset :disabled="correcting">
        <label>{{t('title')}}<input data-testid="edit-name" v-model.trim="editName" maxlength="120" required/></label>
        <label v-if="editing?.season===null && editing.episode===null">{{t('year')}}<input type="number" data-testid="edit-year" v-model.number="editYear" min="1800" max="2199"/></label>
        <small>{{t('editLocal')}}</small>
        <small class="error" role="alert" v-if="editError">{{t(editError)}}</small>
        <div class="row">
          <button type="button" @click="correction?.close()">{{t('cancel')}}</button>
          <button type="button" v-if="editing?.corrected" data-testid="restore-title" @click="saveCorrection(true)">{{t('restoreTitle')}}</button>
          <button class="accent" data-testid="save-title" :disabled="!editName">{{t('apply')}}</button>
        </div>
      </fieldset>
    </form>
  </LibraryDialog>
  <LibraryDialog ref="erase">
    <h2>{{t('clearHistory')}}</h2>
    <p>{{t('clearHistoryScope')}}</p>
    <div class="row">
      <button autofocus @click="erase?.close()">{{t('cancel')}}</button>
      <button class="danger" data-testid="confirm-clear-history" @click="eraseHistory">{{t('clearHistory')}}</button>
    </div>
  </LibraryDialog>
  <LibraryDialog ref="davScan">
    <h2>{{t('index')}} · {{active?.name}}</h2>
    <p>{{t('davScope')}}</p>
    <div class="row">
      <button @click="davScan?.close()">{{t('cancel')}}</button>
      <button class="accent" data-testid="start-scan" @click="active && startDav(active)">{{t('scanNow')}}</button>
    </div>
  </LibraryDialog>
  <LibraryDialog ref="metadata" @close="metadataKey=''">
    <h2>{{t('metadata')}} · {{active?.name}}</h2>
    <p>{{t(metadataProvider==='bangumi'?'bangumiPrivacy':'metadataPrivacy')}}</p>
    <form @submit.prevent="configureMetadata">
      <div v-if="!metadataEnabled" class="row metadata-provider" role="group" :aria-label="t('metadata')">
        <button type="button" :aria-pressed="metadataProvider==='tmdb'" @click="metadataProvider='tmdb';metadataError=''">TMDB</button>
        <button type="button" data-testid="metadata-bangumi" :aria-pressed="metadataProvider==='bangumi'" @click="metadataProvider='bangumi';metadataKey='';metadataError=''">Bangumi</button>
      </div>
      <fieldset v-if="!metadataEnabled && metadataProvider==='tmdb'">
        <label>TMDB API Read Access Token<input v-model.trim="metadataKey" type="password" autocomplete="off" required minlength="16" maxlength="2048"/></label>
      </fieldset>
      <small v-if="metadataProvider==='tmdb'">This product uses the TMDB API but is not endorsed or certified by TMDB.</small>
      <small v-if="metadataError">{{t(metadataError)}}</small>
      <div class="row">
        <button type="button" @click="metadata?.close()">{{t('cancel')}}</button>
        <button class="accent" :disabled="scanning || metadataSaving || active?.id!==metadataSource">{{t(metadataEnabled?'disableMetadata':'enableMetadata')}}</button>
      </div>
    </form>
  </LibraryDialog>
  <LibraryDialog ref="removal" aria-labelledby="remove-title" @cancel="removing && $event.preventDefault()" @close="removalTarget=undefined">
    <h2 id="remove-title">{{t('remove')}} · {{removalTarget?.name}}</h2><p>{{t('confirm')}}</p>
    <div class="row"><button :disabled="removing" @click="removal?.close()">{{t('cancel')}}</button><button class="danger" data-testid="confirm-remove" :disabled="removing" @click="remove">{{t('remove')}}</button></div>
  </LibraryDialog>
</template>
