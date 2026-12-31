import { invoke } from '@tauri-apps/api/core'
import { ref, watch } from 'vue'

export type Section='general'|'sources'|'playback'|'av'|'subs'|'updates'
export const seekSteps=[5,10,15,30,60]
export const networkBuffers=[32,96,256,512]

/** 未指定时按码率自动分配；0 和 1 是策略标识，原有固定容量继续生效。 */
export function bufferLimit(value:string|null) {
  const limit=Number(value)
  return limit===1 || networkBuffers.includes(limit)?limit:0
}

/** 输出设备仅按系统标识匹配，临时断开不清除用户偏好。 */
export function availableOutput(preferred:string|null,outputs:[string,string][]) {
  return preferred && outputs.some(([id])=>id===preferred)?preferred:'auto'
}

/** 快进和后退分别读取；非法值不改变旧版十秒默认值。 */
export function seekSeconds(value:string|null) {
  const seconds=Number(value)
  return seekSteps.includes(seconds)?seconds:10
}

/** 只允许写入预定义的后台异常类型，日志故障不干扰前台。 */
export function backgroundFailure(reason:'scan'|'metadata'|'subtitles') {
  void invoke('background_failure',{reason}).catch(()=>{})
}

/** 兼容旧版目录设置；除非用户明确切换到在线，否则不发送片名。 */
export function subtitleDirectory(storage:Pick<Storage,'getItem'>) {
  return storage.getItem('subtitleScope')==='online'?'':storage.getItem('subtitleDirectory')??''
}

/** 保持与播放器现有持久化键一致；仅用户改动时写入。 */
export function setting(key:string,fallback:string) {
  const value=ref(localStorage.getItem(key)??fallback)
  watch(value,next=>localStorage.setItem(key,next),{flush:'sync'})
  return value
}

/** 播放开关沿用原有两种编码，不将字符串 false 视作开启。 */
export function toggleSetting(key:string,initial=false,booleanString=false) {
  const enabled=booleanString?'true':'on'
  const disabled=booleanString?'false':'off'
  const value=ref((localStorage.getItem(key)??(initial?enabled:disabled))===enabled)
  watch(value,next=>localStorage.setItem(key,next?enabled:disabled),{flush:'sync'})
  return value
}
