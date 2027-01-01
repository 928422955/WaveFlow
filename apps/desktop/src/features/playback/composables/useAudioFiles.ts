import { ref } from 'vue'
import { open } from '@tauri-apps/plugin-dialog'
import { AudioLines, CircleAlert } from 'lucide-vue-next'
import { audioExtensions } from '@/shared/media/audioFiles'
import { playbackRequest } from '../services/playback'
import type { PlaybackState } from './usePlaybackState'

type Mounted={path:string;delay:number}

export function useAudioFiles(model:PlaybackState) {
  const {runtime,playbackId,notice,t,ready}=model
  const mounted=ref(new Map<number,Mounted>())
  const busy=ref(false)
  let epoch=0
  let selected:number|undefined
  let carry:{file:Mounted;select:boolean}[]=[]

  function current() {
    return selected===undefined?undefined:mounted.value.get(selected)
  }

  function select(id:number) {
    selected=mounted.value.has(id)?id:undefined
  }

  function reset(sameCut:boolean) {
    epoch++
    if (!sameCut) {
      carry=[]
    } else if (mounted.value.size && !carry.length) {
      carry=Array.from(mounted.value,([id,file])=>({file,select:id===selected}))
    }
    selected=undefined
    mounted.value.clear()
    busy.value=false
  }

  async function change(input:{path:string}|{remove:number},restore?:Mounted,select=true) {
    if ((!ready.value && !restore) || busy.value || runtime.closing || !playbackId.value) {
      return
    }
    const generation=playbackId.value
    const revision=epoch
    busy.value=true
    try {
      const id=await playbackRequest('audio_sidecar',{generation,...input,select,delay:restore?.delay})
      if (revision!==epoch || generation!==playbackId.value || runtime.closing) {
        return
      }
      if ('remove' in input) {
        mounted.value.delete(id)
        if (selected===id) {
          selected=undefined
        }
        notice.value?.show(AudioLines,t('audioRemoved'))
      } else {
        const file=restore??mounted.value.get(id)??{path:input.path,delay:0}
        mounted.value.set(id,file)
        if (select) {
          selected=id
        }
        if (!restore) {
          notice.value?.show(AudioLines,t('audio'),input.path.split(/[\\/]/).at(-1))
        }
      }
    } catch {
      if (revision===epoch && generation===playbackId.value && !runtime.closing) {
        notice.value?.show(CircleAlert,t('audioFileError'))
      }
    } finally {
      if (revision===epoch && generation===playbackId.value) {
        busy.value=false
      }
    }
  }

  async function restore() {
    const batch=carry
    const generation=playbackId.value
    const revision=epoch
    for (const {file,select} of batch) {
      if (revision!==epoch || generation!==playbackId.value || runtime.closing) {
        return
      }
      await change({path:file.path},file,select)
    }
    if (revision===epoch && generation===playbackId.value) {
      carry=[]
    }
  }

  async function pick() {
    const revision=epoch
    const session=playbackId.value
    const path=await open({multiple:false,filters:[{name:t('audio'),extensions:audioExtensions}]})
    if (path && revision===epoch && session===playbackId.value) {
      await change({path})
    }
  }

  return {mounted,busy,current,select,change,reset,restore,pick}
}
