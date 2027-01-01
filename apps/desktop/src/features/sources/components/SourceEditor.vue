<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import { computed, nextTick, ref } from 'vue'
import { ArrowLeft, ChevronDown, Eye, EyeOff, Play, X } from 'lucide-vue-next'
import { invoke } from '@tauri-apps/api/core'
import { open } from '@tauri-apps/plugin-dialog'
import { sharedFolder, type ProviderKind } from '../model/sharedFolder'
import { isMediaServer, type Item, type Source } from '@/shared/media/domain'
import { icons } from '../model/sourceIcons'
import MediaDevices from './MediaDevices.vue'
import { useDesktopPart } from '@/desktop/context'

const {t}=useI18n()
const {
  failure,playing,expired,player,invalidate,selectSource,cacheDirectory,invalidateMovies,sources,managedId,fail,
  pickFile
}=useDesktopPart('editor')

const editor=ref<HTMLDialogElement>()
const visible=ref(false)
const saving=ref(false)
const picking=ref(true)
const revealPassword=ref(false)
const endpointInput=ref<HTMLInputElement>()
const usernameInput=ref<HTMLInputElement>()
const requiresLogin=ref(false)
const reconnecting=ref<Source>()
const providers:{label:string,kinds:ProviderKind[]}[]=[
  {label:'mediaServers',kinds:['fn','emby','jellyfin','dlna']},
  {label:'fileSources',kinds:['local','smb','dav','http']}
]
const examples={emby:'http://nas.local:8096/emby',jellyfin:'http://nas.local:8096',fn:'http://nas.local:8005',dlna:'http://nas.local:8200/rootDesc.xml',dav:'https://nas.local/dav/',http:'https://example.org/video.mkv',local:'D:\\Movies',smb:'\\\\NAS\\Movies'}
const form=ref(newInput('fn'))
const serverForm=computed(()=>form.value.kind!=='smb' && isMediaServer(form.value.kind))

/** 切换协议时重置地址与凭据，避免串用上一个来源的登录信息。 */
function newInput(kind:ProviderKind) {
  return {kind,name:'',endpoint:'',username:'',password:''}
}

/** 进入具体连接页时只聚焦第一个必填项，不把旧协议的凭据带进来。 */
async function chooseProvider(kind:ProviderKind) {
  form.value=newInput(kind)
  requiresLogin.value=false
  revealPassword.value=false
  picking.value=false
  await nextTick()
  endpointInput.value?.focus()
}

/** 返回选择页时擦除凭据，焦点回到上一步选中的来源。 */
async function backToProviders() {
  const kind=form.value.kind
  form.value=newInput(kind)
  failure.value=''
  picking.value=true
  await nextTick()
  editor.value?.querySelector<HTMLButtonElement>('[data-provider="'+kind+'"]')?.focus()
}

/** 连接期间阻止重复关闭，退出子页优先返回选择页。 */
function cancelEditor() {
  if (saving.value) {
    return
  }
  if (!picking.value && !reconnecting.value) {
    void backToProviders()
    return
  }
  editor.value?.close()
}

/** 显示独立来源编辑器；关闭时清空敏感字段。 */
function showEditor(source?:Source) {
  visible.value=true
  reconnecting.value=source
  picking.value=!source
  revealPassword.value=false
  requiresLogin.value=false
  form.value=newInput(source?.kind??'fn')
  if (source) {
    form.value.endpoint=source.endpoint
    form.value.name=source.name
  }
  failure.value=''
  void nextTick(()=>{
    editor.value?.showModal()
    if (source) {
      usernameInput.value?.focus()
    }
  })
}

/** 保存前验证连通性，失败保留当前协议及地址以便用户修正。 */
async function add() {
  if (saving.value) {
    return
  }
  saving.value=true
  failure.value=''
  try {
    if (reconnecting.value) {
      const source=reconnecting.value
      const interrupted=playing.value
      await invoke('reconnect',{id:source.id,username:form.value.username,password:form.value.password})
      expired.value.delete(source.id)
      form.value.password=''
      editor.value?.close()
      if (interrupted || playing.value) {
        if (interrupted?.id===source.id && interrupted===playing.value) {
          player.value?.retryPlayback()
        }
        return
      }
      invalidate(source.id)
      await selectSource(source)
      return
    }
    const input={...form.value,name:form.value.name.trim()||(form.value.kind==='dlna'?'':t(form.value.kind))}
    if (input.kind==='smb') {
      const path=sharedFolder(input.endpoint)
      if (!path) {
        failure.value='invalidShare'
        return
      }
      input.kind='local'
      input.endpoint=path
      input.name=form.value.name.trim()||path.split('\\').at(-1)||t('smb')
    }
    if ((input.kind==='dav' || form.value.kind==='smb') && !requiresLogin.value) {
      input.username=''
      input.password=''
    }
    const {root,...source}=await invoke<Source & {root?:Item[]}>('add_source',{input,includeRoot:true})
    if (root) {
      cacheDirectory(source.id,'',root)
    }
    invalidateMovies()
    sources.value.push(source)
    managedId.value=source.id
    editor.value?.close()
    await selectSource(source)
  } catch (error) {
    if (form.value.kind==='dlna' && ['invalid','missing','protocol','auth'].includes(String(error))) {
      failure.value='dlnaUnavailable'
      return
    }
    if(error==='shareConflict'){
      failure.value='cinemaTools.conflict'
      return
    }
    fail(error)
  } finally {
    saving.value=false
    form.value.password=''
  }
}

/** 调用原生选择器，取消时保持现有路径不变。 */
async function pickFolder() {
  const path=await open({directory:true,multiple:false})
  if (path) {
    form.value.endpoint=path
    form.value.name ||= path.split(/[\\/]/).at(-1)??''
  }
}

/** 外部打开本地文件时一并关闭来源编辑器。 */
function close() {
  editor.value?.close()
}

defineExpose({showEditor,close,open:visible})
</script>

<template>
  <dialog v-if="visible" class="add-source" ref="editor" aria-labelledby="source-heading" @cancel.prevent="cancelEditor" @click.self="!saving && editor?.close()" @close="visible=false;form.password='';revealPassword=false;failure=''">
    <div class="source-sheet">
      <header class="sheet-bar">
        <button v-if="!picking && !reconnecting" data-testid="provider-back" :disabled="saving" :aria-label="t('returnTo')" @click="backToProviders"><ArrowLeft/></button>
        <h2 id="source-heading"><component v-if="!picking" :is="icons[form.kind]"/>{{t(reconnecting?'reconnect':picking?'add':form.kind)}}</h2>
        <button class="close-sheet" :disabled="saving" :aria-label="t('cancel')" @click="editor?.close()"><X/></button>
      </header>
      <div v-if="picking" class="provider-picker">
        <section v-for="group in providers" :key="group.label" :aria-label="t(group.label)">
          <h3>{{t(group.label)}}</h3>
          <div class="protocols">
            <button v-for="kind in group.kinds" :key="kind" :autofocus="kind==='fn'" :data-provider="kind" :data-testid="'kind-'+kind" :title="t(kind+'Summary')" @click="chooseProvider(kind)">
              <span><component :is="icons[kind]"/></span>
              {{t(kind==='local'?'folders':kind==='http'?'urlSource':kind)}}
              <small>{{t(kind+'Summary')}}</small>
            </button>
          </div>
        </section>
        <div class="single-file">
          <small>{{t('singleFile')}}</small>
          <button data-testid="direct-open" @click="pickFile"><Play fill="currentColor"/>{{t('open')}}</button>
        </div>
      </div>
      <form v-else class="connection" :aria-busy="saving" @input="failure=''" @submit.prevent="add">
        <fieldset :disabled="saving">
          <p v-if="reconnecting" class="cut">{{reconnecting.name}} · {{reconnecting.endpoint}}</p>
          <template v-else>
            <div class="input-group">
              <div class="connection-field">
                <label for="address">{{t(form.kind==='local'?'folders':form.kind==='http'?'urlSource':'address')}}</label>
                <input id="address" ref="endpointInput" v-model.trim="form.endpoint" data-testid="endpoint" required :placeholder="examples[form.kind]" autocomplete="off" spellcheck="false"/>
                <button v-if="form.kind==='local'" type="button" @click="pickFolder">{{t('folder')}}</button>
              </div>
            </div>
            <small>{{t(form.kind==='local'?'localSummary':form.kind+'Tip')}}</small>
          </template>
          <MediaDevices v-if="form.kind==='dlna'" @choose="form.endpoint=$event;failure=''"/>
          <label v-if="form.kind==='dav'||form.kind==='smb'" class="auth-choice">{{t(form.kind==='smb'?'cinemaTools.account':'requiresLogin')}}<input type="checkbox" role="switch" v-model="requiresLogin" @change="form.password='';form.username='';revealPassword=false"/></label>
          <template v-if="serverForm||(['dav','smb'].includes(form.kind) && requiresLogin)">
            <div class="input-group">
              <div class="connection-field">
                <label for="account">{{t('user')}}</label>
                <input id="account" ref="usernameInput" v-model.trim="form.username" data-testid="username" required autocomplete="off" spellcheck="false"/>
              </div>
              <div class="connection-field">
                <label for="secret">{{t('password')}}</label>
                <input id="secret" v-model="form.password" data-testid="password" :type="revealPassword?'text':'password'" :required="serverForm||form.kind==='smb'" autocomplete="off" spellcheck="false"/>
                <button type="button" :aria-label="t(revealPassword?'hidePassword':'showPassword')" @click="revealPassword=!revealPassword"><EyeOff v-if="revealPassword"/><Eye v-else/></button>
              </div>
            </div>
            <small v-if="form.endpoint.toLowerCase().startsWith('http:')">{{t('insecure')}}</small>
          </template>
          <details v-if="!reconnecting" class="source-name">
            <summary data-testid="custom-name"><ChevronDown/>{{t('name')}} · {{form.name || t('optional')}}</summary>
            <input v-model="form.name" data-testid="name" :aria-label="t('name')" :placeholder="t(form.kind)" maxlength="80"/>
          </details>
        </fieldset>
        <div v-if="failure" role="alert" class="error">{{t(failure)}}</div>
        <button class="accent" type="submit" data-testid="save" :disabled="saving || !form.endpoint || (serverForm && (!form.username || !form.password))">
          <span v-if="saving" class="spinner"></span>{{t(saving?'connecting':reconnecting?'reconnect':form.kind==='http'?'saveAddress':'save')}}
        </button>
      </form>
    </div>
  </dialog>
</template>
