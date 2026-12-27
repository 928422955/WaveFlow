<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { getVersion } from '@tauri-apps/api/app'
import { invoke } from '@tauri-apps/api/core'
import { ArrowUpCircle, LoaderCircle, RefreshCw, X } from 'lucide-vue-next'
import { updateDelay, updateFailure } from './updateSchedule'
import history from '../../../CHANGELOG.md?raw'

interface Release { version:string; notes:string }
const props=defineProps<{connected:boolean;playing:boolean}>()
const {t}=useI18n()
const dialog=ref<HTMLDialogElement>()
const release=ref<Release|null>(null)
const current=ref('')
const automatic=ref(localStorage.getItem('automaticUpdates')!=='off')
const checking=ref(false)
const installing=ref(false)
const restored=ref(false)
const result=ref('')
const expanded=ref(false)
const notes=history.split(/\r?\n/).filter(line=>/^#{2,3} |^- /.test(line)).map(line=>line.replaceAll('`',''))
let timer:number|undefined
let stopped=false

/** 同一进程只保留一个计时器，关闭自动更新不影响手动检查和之前已下载的更新。 */
function schedule() {
  window.clearTimeout(timer)
  if (stopped || !import.meta.env.PROD || !restored.value || !automatic.value || !props.connected || props.playing || checking.value || installing.value || !navigator.onLine) {
    return
  }
  const delay=updateDelay(Number(localStorage.getItem('lastUpdateScan')),localStorage.getItem('updateFailed')==='1')
  timer=window.setTimeout(check,delay)
}

/** 自动检查不唤起窗口；仅在原生下载和验签完成后发布就绪状态。 */
async function check() {
  if (checking.value || installing.value || !restored.value || props.playing) {
    return
  }
  checking.value=true
  window.clearTimeout(timer)
  result.value=''
  try {
    release.value=await invoke<Release|null>('check_update')
    result.value=release.value?'':'latest'
    localStorage.removeItem('updateFailed')
  } catch (error) {
    result.value=updateFailure(error)
    localStorage.setItem('updateFailed','1')
  } finally {
    localStorage.setItem('lastUpdateScan',String(Date.now()))
    checking.value=false
    schedule()
  }
}

/** 手动点击始终能查看已下载版本；后台任务尚在运行时直接显示现有状态。 */
function open() {
  if (props.playing || installing.value) {
    return
  }
  expanded.value=false
  dialog.value?.showModal()
  if (!release.value) {
    void check()
  }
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
    result.value=updateFailure(error)
    if (error!=='install' && error!=='busy') {
      release.value=null
    }
    if (!props.playing && !dialog.value?.open) {
      dialog.value?.showModal()
    }
    schedule()
  }
}

watch(()=>[props.connected,props.playing],()=>{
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
  <div class="row update-actions">
    <button v-if="release" class="update-ready" data-testid="update-ready" :aria-label="t('updates.restart',release)" :data-tip="t('updates.restart',release)" :disabled="checking || installing" @click="install">
      <ArrowUpCircle/>{{t(installing?'updates.installing':'updates.ready')}}
    </button>
    <button class="update-check" data-testid="update-check" :disabled="!restored || installing" :aria-label="t('updates.check')" :data-tip="t('updates.check')" @click="open">
      <img src="../src-tauri/icons/icon.ico" alt="" width="25" height="25">
    </button>
    <dialog ref="dialog" class="update-dialog" data-testid="update-dialog" aria-labelledby="updates-title" @click.self="dialog?.close()">
      <section>
        <header class="row">
          <img src="../src-tauri/icons/icon.ico" alt="" width="44" height="44">
          <div class="spacer"><h2 id="updates-title">{{t('updates.title')}}</h2>
            <small>{{t('updates.current')}} · {{current}}</small>
          </div>
          <button v-if="release" data-testid="update-refresh" :disabled="checking || installing" :aria-label="t('updates.check')" :title="t('updates.check')" @click="check"><RefreshCw/></button>
          <button :aria-label="t('close')" @click="dialog?.close()"><X/></button>
        </header>
        <div class="update-body">
          <p v-if="checking || installing" class="row" role="status"><LoaderCircle class="rotating"/>{{t(installing?'updates.installing':'updates.checking')}}</p>
          <p v-else-if="result" data-testid="update-result" :data-state="result" role="status">{{t('updates.'+result)}}</p>
          <template v-if="release">
            <strong>{{t('updates.available')}} · {{release.version}}</strong>
            <p class="release-notes">{{release.notes.replace(/^### /gm,'').replaceAll('`','')}}</p>
          </template>
          <label class="row"><span class="spacer">{{t('updates.auto')}}</span><input v-model="automatic" role="switch" type="checkbox" data-testid="update-auto"></label>
          <details :open="expanded" @toggle="expanded=($event.target as HTMLDetailsElement).open">
            <summary>{{t('updates.notes')}}</summary>
            <template v-for="(line,index) in notes" :key="index">
              <h3 v-if="line.startsWith('## ')">{{line.slice(3)}}</h3>
              <h4 v-else-if="line.startsWith('### ')">{{line.slice(4)}}</h4>
              <p v-else>{{line.slice(2)}}</p>
            </template>
          </details>
        </div>
        <footer class="row">
          <button @click="dialog?.close()">{{t('updates.later')}}</button>
          <button v-if="release" class="primary" :disabled="checking || installing" @click="install">{{t('updates.install')}}</button>
          <button v-else class="primary" :disabled="checking || installing" data-testid="update-retry" @click="check">{{t(result && result!=='latest'?'updates.retry':'updates.check')}}</button>
        </footer>
      </section>
    </dialog>
  </div>
</template>

<style scoped>
.update-actions { gap: 5px }
.update-check { padding: 5px; background: transparent; border-radius: 50% }
.update-check:hover { background: var(--line) }
.update-ready { font-size: 13px; color: var(--accent); background: var(--tint); border-radius: 20px; padding: 7px 12px; gap: 6px; white-space: nowrap }
.update-ready:hover { background: #ffb46c30 }
.update-dialog { padding: 0; width: 420px; border-radius: 21px; background: var(--menu); box-shadow: var(--lift) }
.update-dialog section { display: flex; flex-direction: column; max-height: min(560px,80vh) }
.update-dialog header,.update-dialog footer { padding: 18px 22px }
.update-dialog header button { border-radius: 50%; padding: 7px }
.update-dialog h2 { font-size: 18px }
.update-body { padding: 0 22px; overflow-y: auto; font-size: 14px }
.update-body p { margin-bottom: 12px; overflow-wrap: anywhere }
.update-body label,.update-body summary { border-top: 1px solid var(--line); padding: 13px 0; cursor: pointer }
.update-body summary { color: var(--accent) }
.update-body h4 { margin: 6px 0 }
.release-notes { white-space: pre-line; margin-top: 8px }
.update-dialog footer { justify-content: flex-end; border-top: 1px solid var(--line) }
.update-dialog footer button { padding: 8px 17px; border-radius: 20px; font-size: 14px }
</style>
