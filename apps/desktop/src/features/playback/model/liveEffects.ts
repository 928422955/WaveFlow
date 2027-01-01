import { audioRoute, outputKey } from '@/shared/media/audioRoute'
import { presets } from '@/shared/media/equalizer'

export type SoundPreview={preset?:string;gain?:boolean;bypass?:boolean}

export function effectiveRoute(device:string,read:(key:string)=>string|null,filmKey:string,preview:SoundPreview={}) {
  const overrides=new Map<string,string>()
  if (preview.bypass) {
    for (const [field,value] of Object.entries({eq:'[]',replayGain:'false',nightMode:'false',soundProfile:'original'})) {
      overrides.set(outputKey(device,field),value)
    }
  } else {
    if (preview.preset && Object.hasOwn(presets,preview.preset)) {
      overrides.set(outputKey(device,'eq'),JSON.stringify(presets[preview.preset as keyof typeof presets]))
    }
    if (preview.gain!==undefined) {
      overrides.set(outputKey(device,'replayGain'),String(preview.gain))
    }
  }
  return audioRoute(device,key=>overrides.get(key)??read(key),filmKey)
}
