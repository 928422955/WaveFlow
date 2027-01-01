import {onBeforeUnmount,shallowRef} from 'vue'
import {Channel,invoke} from '@tauri-apps/api/core'
import type {Card,Source} from '@/shared/media/domain'

export function usePosterClip(){
  const clip=shallowRef('')
  let ticket=''
  let timer=0
  function reset(){
    window.clearTimeout(timer)
    if(clip.value){URL.revokeObjectURL(clip.value)}
    clip.value=''
    if(ticket){
      void invoke('stop_poster',{ticket}).catch(()=>{})
      ticket=''
    }
  }
  async function play(id:string,key:string,network:boolean){
    const request=crypto.randomUUID()
    ticket=request
    const frames=new Channel<ArrayBuffer>()
    frames.onmessage=bytes=>{
      if(ticket!==request){return}
      if(document.hidden){reset();return}
      const previous=clip.value
      clip.value=URL.createObjectURL(new Blob([bytes],{type:'image/jpeg'}))
      if(previous){URL.revokeObjectURL(previous)}
    }
    try {await invoke('poster_clip',{id,key,ticket,frames,network})}
    catch {return}
    finally {if(ticket===request){reset()}}
  }
  function hover(event:PointerEvent,item:Card,source?:Source){
    reset()
    if(event.pointerType!=='mouse' || !source || item.folder || item.setName ||
      source.endpoint.startsWith('\\\\') || window.matchMedia('(prefers-reduced-motion: reduce)').matches ||
      document.hidden){return}
    const network=source.kind!=='local'
    if(network ? !['dav','fn','emby','jellyfin'].includes(source.kind) || localStorage.getItem('poster.network')!=='on'
      :localStorage.getItem('poster.clip')==='off'){return}
    timer=window.setTimeout(()=>void play(source.id,item.key,network),network?1250:850)
  }
  onBeforeUnmount(reset)
  return {clip,hover,reset}
}
