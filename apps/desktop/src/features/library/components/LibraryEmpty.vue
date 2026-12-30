<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import { FolderOpen, Plus } from 'lucide-vue-next'

const emit=defineEmits<{add:[],open:[]}>()
const {t}=useI18n()
const {t:copy}=useI18n({
  useScope:'local',
  messages:{
    'zh-CN':{title:'媒体库为空',hint:'添加文件夹或连接服务器，浏览其中的影片。'},
    'zh-TW':{title:'媒體庫是空的',hint:'加入資料夾或連接伺服器，瀏覽其中的影片。'},
    en:{title:'Your library is empty',hint:'Add a folder or connect to a server to browse your videos.'}
  }
})
</script>

<template>
  <section class="library-empty">
    <svg class="stack" viewBox="0 0 64 56" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" aria-hidden="true">
      <path d="M20 5h24M13 12h38" opacity=".6"/>
      <rect x="5" y="19" width="54" height="34" rx="7"/>
      <path d="M28 29v14l11-7z" fill="currentColor" stroke-linejoin="round"/>
    </svg>
    <h1>{{copy('title')}}</h1>
    <p>{{copy('hint')}}</p>
    <div class="row">
      <button class="primary" data-testid="add" :aria-label="t('add')" @click="emit('add')">
        <Plus aria-hidden="true"/>{{t('add')}}
      </button>
      <button class="glass" data-testid="open-file" :title="t('open')+' · Ctrl+O'" @click="emit('open')">
        <FolderOpen aria-hidden="true"/>{{t('open')}}
      </button>
    </div>
    <small>{{t('dropToPlay')}}</small>
  </section>
</template>

<style scoped>
.library-empty { margin: auto; padding: 24px 20px 64px; display: grid; justify-items: center; text-align: center; overflow-y: auto }
.stack { width: 56px; height: 49px; margin-bottom: 18px; color: var(--muted) }
h1 { font-size: 19px; font-weight: 600 }
p { margin-top: 5px; font-size: 14px; text-wrap: balance }
.row { margin: 23px 0 15px; justify-content: center; flex-wrap: wrap }
button { padding: 9px 18px; gap: 7px; font-size: 14px; font-weight: 500 }
button svg { width: 17px; height: 17px }
</style>
