import { onBeforeUnmount, onMounted, ref, type Ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { getCurrentWebview } from '@tauri-apps/api/webview'
import { invoke } from '@tauri-apps/api/core'
import { open } from '@tauri-apps/plugin-dialog'
import { isAudioPath } from '@/shared/media/audioFiles'
import { fileQueue, subtitleExtensions, videoExtensions, type Selection, type Source } from '@/shared/media/domain'
import type LibrarySearch from '@/features/library/components/LibrarySearch.vue'
import type Player from '@/features/playback/components/Player.vue'

interface InputContext {
  active:Ref<Source|undefined>
  playing:Ref<Selection|undefined>
  player:Ref<InstanceType<typeof Player>|undefined>
  settingsOpen:Ref<boolean>
  search:Ref<string>
  openFiles:(paths:string[])=>void
  preparePlayback:()=>void
  travel:(direction:number)=>unknown
  toggleSettings:(open:boolean)=>Promise<void>
}

/** 桌面快捷键、侧键和文件拖放只注册一次，路由页面只提供当前焦点目标。 */
export function useDesktopInput(context:InputContext) {
  const {t}=useI18n()
  const {active,playing,player,settingsOpen,search,openFiles,travel,toggleSettings}=context
  const finder=ref<InstanceType<typeof LibrarySearch>>()
  const menu=ref<HTMLDetailsElement>()
  const dragging=ref<'video'|'subtitle'|'audio'>()
  let dropListener:Promise<()=>void>|undefined
  const sortMenu=ref<HTMLDetailsElement>()

  /** 支持鼠标侧键，不接管模态层和播放期间的输入。 */
  function sideButton(event:MouseEvent) {
    if (playing.value || document.querySelector('dialog[open]') || ![3,4].includes(event.button)) {
      return
    }
    event.preventDefault()
    void travel(event.button===3?-1:1)
  }

  /** 独立打开文件不会为父目录创建持久化媒体源。 */
  async function pickFile() {
    context.preparePlayback()
    const paths=await open({multiple:true,filters:[{name:t('video'),extensions:videoExtensions}]})
    if (paths) {
      openFiles(paths)
    }
  }

  /** 拖入预览和松手使用同一套格式判断，混合文件不提示可播放。 */
  function dropKind(paths:string[]) {
    if (document.querySelector('dialog[open]')) {
      return
    }
    if (paths.length===1 && subtitleExtensions.includes(paths[0].split('.').pop()?.toLowerCase()??'')) {
      return playing.value?'subtitle':undefined
    }
    if (paths.length===1 && isAudioPath(paths[0])) {
      return playing.value?'audio':undefined
    }
    return fileQueue(paths).length?'video':undefined
  }

  /** 只接受明确的视频队列或当前播放中的单份字幕，已有对话框不被拖放打断。 */
  function handleDrop(paths:string[]) {
    switch (dropKind(paths)) {
      case 'audio':
      case 'subtitle':
        void player.value?.attachPath(paths[0])
        break
      case 'video':
        openFiles(paths)
        break
      default:
        if (paths.length===1 && !document.querySelector('dialog[open]')) {
          const current=playing.value
          void invoke<string|null>('disc_entry',{path:paths[0]}).then(entry=>{
            if (entry && current===playing.value && !document.querySelector('dialog[open]')) {
              openFiles([entry])
            }
          }).catch(()=>{})
        }
    }
  }

  /** Ctrl/Cmd+O 可随时选片，跨源检索只用于片库；不劫持编辑窗口的输入。 */
  function findShortcut(event:KeyboardEvent) {
    if (event.defaultPrevented || document.querySelector('.choice-list')) {
      return
    }
    if (!playing.value && !event.isComposing && !document.querySelector('dialog[open]')) {
      if (event.code==='Comma' && (event.ctrlKey || event.metaKey)) {
        event.preventDefault()
        toggleSettings(true)
        return
      }
      if (settingsOpen.value) {
        if (event.key==='Escape' || event.altKey && event.key==='ArrowLeft') {
          event.preventDefault()
          toggleSettings(false)
        }
        return
      }
      if (event.target instanceof HTMLInputElement && !(event.target.type==='search' && event.code==='KeyK' && (event.ctrlKey || event.metaKey))) {
        return
      }
      if (event.key==='Escape' && sortMenu.value?.open) {
        sortMenu.value.open=false
        return
      }
      const back=event.key==='Escape' && !menu.value?.open
      if (back || event.altKey && ['ArrowLeft','ArrowRight'].includes(event.key)) {
        event.preventDefault()
        void travel(event.key==='ArrowRight'?1:-1)
        return
      }
    }
    if (event.isComposing || event.repeat || event.altKey || event.shiftKey || !(event.ctrlKey||event.metaKey) || document.querySelector('dialog[open]')) {
      return
    }
    if (event.code==='KeyO') {
      event.preventDefault()
      void pickFile()
      return
    }
    if (!active.value || playing.value || event.code!=='KeyK') {
      return
    }
    event.preventDefault()
    finder.value?.show(search.value)
  }

  onMounted(()=>{
    window.addEventListener('mouseup',sideButton)
    window.addEventListener('keydown',findShortcut)
    dropListener=getCurrentWebview().onDragDropEvent(({payload})=>{
      if (payload.type==='over') {
        return
      }
      dragging.value=payload.type==='enter'?dropKind(payload.paths):undefined
      if (payload.type==='drop') {
        handleDrop(payload.paths)
      }
    }).catch(()=>()=>{})
  })
  onBeforeUnmount(()=>{
    window.removeEventListener('mouseup',sideButton)
    window.removeEventListener('keydown',findShortcut)
    void dropListener?.then(stop=>stop())
  })
  return {finder,menu,sortMenu,dragging,pickFile}
}
