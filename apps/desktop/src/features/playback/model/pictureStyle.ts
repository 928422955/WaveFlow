import type {Frame} from './framing'
export const styles={
  natural:{brightness:0,contrast:0,saturation:0},
  cinema:{brightness:-1,contrast:5,saturation:-3},
  vivid:{brightness:2,contrast:8,saturation:12}
}
export const tones=['auto','bt.2390','spline'] as const
export type Tone=typeof tones[number]
export type Look={colors:typeof styles.natural;frame:Frame;tone:Tone;effects?:{sharpen:number;ids:string[];bypass:boolean}}
export function parseLook(raw:string|null):Look|undefined{
  try {
    const look=JSON.parse(raw??'null') as Look
    const {zoom,panX,panY,cropX,cropY,rotate}=look.frame
    const effects=look.effects
    if(effects && (!Number.isInteger(effects.sharpen) || effects.sharpen<0 || effects.sharpen>100 ||
      typeof effects.bypass!=='boolean' || !Array.isArray(effects.ids) || !effects.ids.every(id=>typeof id==='string'))){return}
    if(tones.includes(look.tone) && [0,90,180,270].includes(rotate) && Number.isFinite(zoom) && zoom>=1 && zoom<=4 &&
      [panX,panY].every(value=>Number.isFinite(value) && Math.abs(value)<=0.5) &&
      [cropX,cropY].every(value=>Number.isInteger(value) && value>=0 && value<=25) &&
      [look.colors.brightness,look.colors.contrast,look.colors.saturation].every(value=>Number.isInteger(value) && Math.abs(value)<=100)){
      return look
    }
  } catch {return}
}
export function edges(data:Uint8ClampedArray,width:number,height:number){
  function depth(vertical:boolean,reverse:boolean){
    const size=vertical?height:width
    const span=vertical?width:height
    for(let index=0;index<=size/4;index++){
      const line=reverse?size-index-1:index
      let visible=0
      for(let pixel=0;pixel<span;pixel++){
        const start=(vertical?line*width+pixel:pixel*width+line)*4
        if(Math.max(data[start],data[start+1],data[start+2])>30){visible++}
      }
      if(visible>span*0.015){return Math.floor(index*100/size)}
    }
    return -1
  }
  const sides=[depth(false,false),depth(false,true)]
  const bars=[depth(true,false),depth(true,true)]
  if([sides,bars].some(([first,last])=>Math.min(first,last)<0 || Math.abs(first-last)>1)){return}
  return {cropX:Math.min(...sides),cropY:Math.min(...bars)}
}
export function stableCrop(samples:ReturnType<typeof edges>[]){
  const valid=samples.filter(value=>value!==undefined)
  if(valid.length<3){return}
  const [first]=valid
  if(valid.some(value=>Math.abs(value.cropX-first.cropX)>1 || Math.abs(value.cropY-first.cropY)>1)){return}
  const cropX=Math.min(...valid.map(value=>value.cropX))
  const cropY=Math.min(...valid.map(value=>value.cropY))
  if(Math.max(cropX,cropY)>=2){return {cropX,cropY}}
}
