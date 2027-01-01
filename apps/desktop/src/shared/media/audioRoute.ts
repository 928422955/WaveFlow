import { equalizerBands } from './equalizer'

export const audioChannels=['auto','stereo','5.1','7.1'] as const
export const outputModes=['shared','exclusive','bitstream'] as const
export const soundProfiles=['original','voice','headphones','bass','level'] as const
type ReadSetting=(key:string)=>string|null

/** 保留系统默认端点的旧偏好；独立设备按原生标识隔离。 */
export function outputKey(device:string,key:string) {
  return device==='auto'?key:'output:'+encodeURIComponent(device)+':'+key
}

/** 读取设备配置；不按显示名猜测设备，未知配置退回共享模式。 */
export function audioRoute(device:string,read:ReadSetting,filmKey:string) {
  const get=(key:string)=>read(outputKey(device,key))
  const channels=audioChannels.find(value=>value===get('channels'))??(get('stereo')==='true'?'stereo':'auto')
  const delay=Number(device==='auto'?read(filmKey):get('delay'))
  const eq=equalizerBands(get('eq'))
  const replayGain=get('replayGain')==='true'
  const night=get('nightMode')==='true'
  const profile=soundProfiles.find(value=>value===get('soundProfile'))??'original'
  const processing=night || replayGain || profile!=='original' || eq.some(Boolean)
  return {
    device,channels,night,profile,eq,replayGain,processing,
    delay:Number.isFinite(delay) && Math.abs(delay)<=10?delay:0,
    mode:!processing && device.startsWith('wasapi/')?outputModes.find(value=>value===get('mode'))??'shared':'shared'
  }
}

/** 自动声道沿用系统布局，显式选项只允许播放器已支持的声道。 */
export function channelChoices(translate:(key:string)=>string) {
  return audioChannels.map(value=>({value,label:value==='auto'?translate('followSystem'):value==='stereo'?translate('stereo'):value}))
}

/** 独占和透传仅在选择具体 WASAPI 端点后出现。 */
export function modeChoices(translate:(key:string)=>string) {
  return outputModes.map(value=>({value,label:translate('output_'+value)}))
}
