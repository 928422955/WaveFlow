import { computed,ref,watch } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import type { PlaybackState } from './usePlaybackState'
import type { useFraming } from './useFraming'
import type { useLivePicture } from './useLivePicture'
import { styles,tones,edges,stableCrop,parseLook,type Tone,type Look } from '../model/pictureStyle'
import { playbackRequest } from '../services/playback'
import { preferenceKey,preferenceScopes } from '../model/preferences'
import type { PlaybackCallbacks } from '../model/session'

export function useLooks(model:PlaybackState,framing:ReturnType<typeof useFraming>,send:PlaybackCallbacks['submitControl'],picture:ReturnType<typeof useLivePicture>){
  const {state,ready,colors,progressKey,playbackId,adjustments,adjustmentFailed,runtime,t}=model
  const tone=ref<Tone>('auto')
  const saved=ref(false)
  const seriesSaved=ref(false)
  const busy=ref(false)
  const message=ref('')
  const automatic=ref(localStorage.getItem('autoCrop')==='on')
  let compared:Look|undefined
  let toneChange=0
  const profile=computed(()=>{
    const scopes=preferenceScopes(model.props.item)
    return scopes.has('series')?preferenceKey(scopes,'series','picture'):undefined
  })
  const choices=computed(()=>tones.filter(value=>value!=='spline'||state.value?.renderer==='gpu-next'))
  const preset=computed(()=>Object.entries(styles).find(([,style])=>adjustments.every(field=>style[field]===colors.value[field]))?.[0]??'custom')
  let revision=0
  let carry:Look|undefined
  function snapshot():Look{
    return {tone:tone.value,frame:{...framing.frame.value},colors:{...colors.value},effects:picture.settings.value}
  }
  function reset(same:boolean){
    carry=same?carry??compared??snapshot():undefined
    compared=undefined
    toneChange++
    revision++
    busy.value=false
    message.value=''
    tone.value='auto'
  }
  function save(series:boolean){
    const key=series?profile.value:progressKey('picture')
    if(!key){return}
    const flag=series?seriesSaved:saved
    try {
      if(flag.value){localStorage.removeItem(key)}else{localStorage.setItem(key,JSON.stringify(compared??snapshot()))}
    }catch{message.value=t('adjustError');return}
    flag.value=!flag.value
    message.value=flag.value?t('studio.saved'):''
  }
  async function changeTone(value:string){
    const generation=playbackId.value
    if(!choices.value.includes(value as Tone)){return}
    const request=++toneChange
    try {
      await playbackRequest('control',{generation,action:{type:'toneMapping',value}})
      if(playbackId.value===generation && request===toneChange){tone.value=value as Tone;adjustmentFailed.value=false}
    } catch {if(playbackId.value===generation && request===toneChange){adjustmentFailed.value=true}}
  }
  function style(value:string){
    if(Object.hasOwn(styles,value)){
      for(const field of adjustments){void send(field,styles[value as keyof typeof styles][field])}
    }
  }
  function compare(active:boolean){
    if(active && !compared){
      compared=snapshot()
      style('natural')
      if(tone.value!=='auto'){void changeTone('auto')}
      if(compared.effects){picture.update({...compared.effects,bypass:true})}
    }else if(!active && compared){
      for(const field of adjustments){void send(field,compared.colors[field])}
      if(compared.tone!=='auto'){void changeTone(compared.tone)}
      if(compared.effects){picture.update(compared.effects)}
      compared=undefined
    }
  }
  function toggleAuto(){
    automatic.value=!automatic.value
    localStorage.setItem('autoCrop',automatic.value?'on':'off')
    if(automatic.value){void detect()}else{
      revision++
      busy.value=false
      framing.update({...framing.frame.value,cropX:0,cropY:0})
    }
  }
  watch([ready,()=>state.value?.width,()=>state.value?.height],([loaded,width,height],_,cleanup)=>{
    if(!loaded || !width || !height || !automatic.value || saved.value || seriesSaved.value){return}
    const original=framing.frame.value
    const timer=window.setTimeout(()=>{
      if(automatic.value && !saved.value && !seriesSaved.value && original===framing.frame.value && !state.value?.seeking){void detect()}
    },2400)
    cleanup(()=>window.clearTimeout(timer))
  })
  watch(ready,loaded=>{
    if(!loaded){return}
    const current=parseLook(localStorage.getItem(progressKey('picture')))
    const series=profile.value?parseLook(localStorage.getItem(profile.value)):undefined
    saved.value=!!current
    seriesSaved.value=!!series
    const look=carry??current??series
    carry=undefined
    if(!look){return}
    if(look.effects && !picture.settings.value){picture.update(look.effects)}
    framing.update(look.frame)
    if(look.tone!=='auto'){void changeTone(look.tone)}
    for(const field of adjustments){
      if(colors.value[field]!==look.colors[field]){void send(field,look.colors[field])}
    }
  })
  async function detect(){
    const video=state.value
    if(!video || video.network || video.sourceRotation || video.duration<5 || busy.value){return}
    const generation=playbackId.value
    const job=++revision
    const original=framing.frame.value
    busy.value=true
    message.value=''
    try {
      const samples=[]
      const canvas=document.createElement('canvas')
      const context=canvas.getContext('2d',{willReadFrequently:true})!
      for(const ratio of [0.18,0.38,0.6,0.81]){
        if(job!==revision || runtime.closing || generation!==playbackId.value){return}
        const bytes=await invoke<ArrayBuffer>('preview_frame',{generation,position:video.duration*ratio})
        const image=await createImageBitmap(new Blob([bytes]))
        canvas.width=image.width
        canvas.height=image.height
        context.drawImage(image,0,0)
        image.close()
        samples.push(edges(context.getImageData(0,0,canvas.width,canvas.height).data,canvas.width,canvas.height))
      }
      if(job!==revision || runtime.closing || generation!==playbackId.value || original!==framing.frame.value){return}
      const crop=stableCrop(samples)
      if(!crop){message.value=t('studio.noBars');return}
      framing.update({...original,...crop,panX:0,panY:0})
    }catch{if(job===revision){message.value=t('adjustError')}}finally{if(job===revision){busy.value=false}}
  }
  return {tone,choices,preset,saved,seriesSaved,profile,changeTone,style,detect,busy,message,save,reset,automatic,toggleAuto,compare}
}
