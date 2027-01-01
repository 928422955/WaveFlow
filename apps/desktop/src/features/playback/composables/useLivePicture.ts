import { onScopeDispose,ref,watch } from 'vue'
import type { PlaybackState } from './usePlaybackState'
import { playbackRequest } from '../services/playback'
import { serialValue } from '../model/playbackTools'

type Settings={sharpen:number;ids:string[];bypass:boolean}

export function useLivePicture(model:PlaybackState) {
  const {playbackId,runtime,state,ready,adjustmentFailed}=model
  const library=ref<{id:string;name:string;enabled:boolean}[]>([])
  const settings=ref<Settings>()
  let serial=0
  let epoch=0
  let timer:number|undefined
  let changed=false
  let writer=createWriter()

  function createWriter() {
    const revision=epoch
    return serialValue(async (target:{generation:number;value:Settings})=>{
      const {generation,value}=target
      if (revision===epoch && generation===playbackId.value && !runtime.closing) {
        await playbackRequest('live_picture',{generation,sharpen:value.bypass?0:value.sharpen,ids:value.bypass?[]:value.ids})
      }
    })
  }

  async function read(reverted=false) {
    const generation=playbackId.value
    const current=++serial
    try {
      const [strength,ids]=await playbackRequest('live_picture',{generation})
      if (serial===current && generation===playbackId.value) {
        settings.value={sharpen:strength,ids,bypass:false}
        adjustmentFailed.value=reverted
      }
    } catch {
      if (serial===current) {
        adjustmentFailed.value=true
      }
    }
  }

  async function load() {
    const generation=playbackId.value
    const revision=epoch
    try {
      const entries=await playbackRequest('shader_library',{action:'list'})
      if (revision===epoch && generation===playbackId.value && !runtime.closing) {
        library.value=entries
        if (!settings.value) {
          await read()
        }
      }
    } catch {
      if (revision===epoch && generation===playbackId.value) {
        adjustmentFailed.value=true
      }
    }
  }

  function update(value:Settings,drag=false) {
    const generation=playbackId.value
    if (!generation || !ready.value || runtime.closing) {
      return
    }
    changed=true
    settings.value=value
    const current=++serial
    const submit=async()=>{
      try {
        await writer.set({generation,value})
        if (serial===current) {
          adjustmentFailed.value=false
        }
      } catch {
        if (serial===current) {
          await read(true)
        }
      }
    }
    if (drag) {
      if (timer===undefined) {
        timer=window.setTimeout(()=>{
          timer=undefined
          if (settings.value && generation===playbackId.value && ready.value) {
            update(settings.value)
          }
        },75)
      }
    } else {
      window.clearTimeout(timer)
      timer=undefined
      void submit()
    }
  }

  function defaults() {
    update({sharpen:Math.round(Math.max(0,Math.min(100,Number(localStorage.getItem('sharpen'))||0))),
      ids:library.value.filter(entry=>entry.enabled).map(entry=>entry.id),bypass:false})
  }

  function reset(sameCut:boolean) {
    epoch++
    serial++
    window.clearTimeout(timer)
    timer=undefined
    writer=createWriter()
    if (!sameCut || !changed) {
      changed=false
      settings.value=undefined
    }
  }

  watch(ready,loaded=>{
    if (loaded && changed && settings.value) {
      update(settings.value)
    }
  })
  watch(()=>state.value?.previewReverted,reverted=>{
    if (reverted) {
      void read(true)
    }
  })
  onScopeDispose(()=>reset(false))
  return {settings,library,load,update,defaults,reset}
}
