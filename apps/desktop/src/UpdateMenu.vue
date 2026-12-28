<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { getVersion } from '@tauri-apps/api/app'
import { Channel, invoke } from '@tauri-apps/api/core'
import { ArrowUpCircle, CircleCheck, LoaderCircle } from 'lucide-vue-next'
import { backgroundFailure } from './settings'
import { updateDelay, updateFailure } from './updateSchedule'
import history from '../../../CHANGELOG.md?raw'

interface Release { version:string; notes:string }
const props=defineProps<{showSettings:boolean;playing:boolean}>()
const {t}=useI18n()
const dialog=ref<HTMLDialogElement>()
const release=ref<Release|null>(null)
const current=ref('')
const automatic=ref(localStorage.getItem('automaticUpdates')!=='off')
const checking=ref(false)
const installing=ref(false)
const restored=ref(false)
const result=ref('')
const download=ref('')
const installError=ref('')
const notes=history.split(/\r?\n/).filter(line=>/^#{2,3} |^- /.test(line)).map(line=>line.replaceAll('`',''))
let timer:number|undefined
let stopped=false

/** 同一进程只保留一个计时器，关闭自动更新不影响手动检查和之前已下载的更新。 */
function schedule() {
  window.clearTimeout(timer)
  if (stopped || !import.meta.env.PROD || !restored.value || !automatic.value || dialog.value?.open || props.playing || checking.value || installing.value || !navigator.onLine) {
    return
  }
  const delay=updateDelay(Number(localStorage.getItem('lastUpdateScan')),localStorage.getItem('updateFailed')==='1')
  timer=window.setTimeout(check,delay)
}

/** 自动检查不唤起窗口；仅在原生下载和验签完成后发布就绪状态。 */
async function check(manual=false) {
  if (checking.value || installing.value || !restored.value || props.playing) {
    return
  }
  checking.value=true
  window.clearTimeout(timer)
  result.value=''
  try {
    download.value=''
    const progress=new Channel<[number,number|null,boolean]>(([bytes,total,verifying])=>{
      if (verifying) {
        download.value=t('settings.verifying')
        return
      }
      const amount=total?Math.min(100,Math.floor(100*bytes/total))+'%':(bytes/1048576).toFixed(1)+' MB'
      download.value=t('settings.downloading')+' · '+amount
    })
    release.value=await invoke<Release|null>('check_update',{progress})
    result.value=release.value?'':'latest'
    localStorage.removeItem('updateFailed')
  } catch (error) {
    if (manual || props.showSettings) {
      result.value=updateFailure(error)
    }
    if (!manual) {
      backgroundFailure('update')
    }
    localStorage.setItem('updateFailed','1')
  } finally {
    localStorage.setItem('lastUpdateScan',String(Date.now()))
    checking.value=false
    schedule()
  }
}

/** 只有准备就绪的包才能进入重启确认；打开和取消均不触发安装。 */
function confirmRestart() {
  if (props.playing || installing.value || checking.value || !release.value) {
    return
  }
  installError.value=''
  dialog.value?.showModal()
}

/** 安装只能由显式点击触发，应用不会在定时器中重启。 */
async function install() {
  if (props.playing || checking.value || installing.value || !release.value) {
    return
  }
  installing.value=true
  try {
    await invoke('install_update',{version:release.value.version})
  } catch (error) {
    installing.value=false
    installError.value=updateFailure(error)
    if (error!=='install' && error!=='busy') {
      release.value=null
    }
    if (!props.playing && !dialog.value?.open) {
      dialog.value?.showModal()
    }
    schedule()
  }
}

watch(()=>props.playing,()=>{
  if (props.playing) {
    dialog.value?.close()
  }
  schedule()
})
watch(automatic,enabled=>{
  localStorage.setItem('automaticUpdates',enabled?'on':'off')
  schedule()
})
onMounted(async()=>{
  window.addEventListener('online',schedule)
  window.addEventListener('offline',schedule)
  current.value=await getVersion()
  if (import.meta.env.PROD) {
    release.value=await invoke<Release|null>('restore_update').catch(()=>null)
  }
  restored.value=true
  schedule()
})
onBeforeUnmount(()=>{
  stopped=true
  window.clearTimeout(timer)
  window.removeEventListener('online',schedule)
  window.removeEventListener('offline',schedule)
})
</script>

<template>
  <button v-if="release" class="update-ready" data-testid="update-ready" :aria-label="t('updates.restart',release)" :data-tip="t('updates.restart',release)" :disabled="checking || installing" @click="confirmRestart"><ArrowUpCircle/></button>
  <Teleport v-if="showSettings && !playing" defer to="#update-panel">
    <div class="pref">
      <div class="row">
        <LoaderCircle v-if="checking" class="rotating"/>
        <CircleCheck v-else-if="result==='latest'"/>
        <ArrowUpCircle v-else-if="release"/>
        <div>
          <strong v-if="checking" role="status">{{download||t('settings.checking')}}</strong>
          <strong v-else-if="result" data-testid="update-result" :data-state="result" role="status">{{t('updates.'+result)}}</strong>
          <strong v-else>{{release?t('updates.available')+' · '+release.version:'WaveFlow'}}</strong>
          <small>{{t('updates.current')}} · {{current}}</small>
        </div>
      </div>
      <button data-testid="update-check" :disabled="!restored || checking || installing" @click="check(true)">{{t('updates.check')}}</button>
    </div>
    <div v-if="release" class="pref">
      <span class="notes">{{release.notes.replace(/^### /gm,'').replaceAll('`','')}}</span>
      <button class="primary" :disabled="installing || checking" data-testid="settings-install" @click="confirmRestart">{{t('updates.install')}}</button>
    </div>
    <label class="pref auth-choice">
      <span>{{t('updates.auto')}}<small>{{t('settings.autoHint')}}</small></span>
      <input v-model="automatic" role="switch" type="checkbox" data-testid="update-auto">
    </label>
    <section class="log">
      <small>{{t('updates.notes')}}</small>
      <template v-for="(line,index) in notes" :key="index">
        <h3 v-if="line.startsWith('## ')">{{line.slice(3)}}</h3>
        <h4 v-else-if="line.startsWith('### ')">{{line.slice(4)}}</h4>
        <p v-else>{{line.slice(2)}}</p>
      </template>
    </section>
  </Teleport>
  <Teleport to="body">
    <dialog ref="dialog" class="update-dialog" data-testid="update-dialog" aria-labelledby="updates-title" @close="schedule" @cancel="installing && $event.preventDefault()" @click.self="!installing && dialog?.close()">
      <h2 id="updates-title">{{t(installError?'updates.title':'settings.restart')}}</h2>
      <p v-if="installError" data-testid="update-error" role="alert" :data-state="installError">{{t('updates.'+installError)}}</p>
      <p v-else-if="release">WaveFlow {{current}} → {{release.version}}</p>
      <footer class="row">
        <button autofocus :disabled="installing" data-testid="update-later" @click="dialog?.close()">{{t(installError?'close':'updates.later')}}</button>
        <button v-if="release" class="primary" :disabled="checking || installing" data-testid="update-confirm" @click="install">{{t(installing?'updates.installing':'updates.install')}}</button>
      </footer>
    </dialog>
  </Teleport>
</template>

<style scoped>
.update-ready,.pref svg { color: var(--accent) }
.update-ready svg { width: 21px; height: 21px }
.notes { max-height: 150px; overflow: auto; white-space: pre-line; overflow-wrap: anywhere; font-size: 14px }
.log { margin-top: 36px }
.log h3 { font-size: 16px; margin: 20px 0 8px }
.log h4 { margin: 14px 0 7px }
.log p { color: #c4c3cb; font-size: 14px; margin: 7px 0 }
.update-dialog { width: min(360px,72vw); background: var(--menu) }
.update-dialog h2 { font-size: 19px }
.update-dialog p { color: var(--muted) }
.update-dialog footer { justify-content: flex-end; margin-top: 25px }
.update-dialog footer button { padding: 9px 18px; border-radius: 20px; font-size: 14px }
</style>
