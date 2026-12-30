import { type Version, type Snapshot } from './types'

/** 使用原始像素尺寸而非按高度推断档位，避免将宽银幕或裁切片源错误分类。 */
export function qualityLabel(source:Version|undefined,snapshot?:Snapshot) {
  const width=source?.width||snapshot?.width
  const height=source?.height||snapshot?.height
  const dimensions=width && height?width+' × '+height:height && height+'p'
  const bitrate=source?.bitrate
  return [dimensions,source?.codec||snapshot?.codec?.toUpperCase(),
    bitrate && bitrate>0?(bitrate/1_000_000).toFixed(1)+' Mbps':''].filter(Boolean).join(' · ')
}

/** 沿用普通文件原来的存储键；服务器不同版本不共用进度或字幕选择。 */
export function playbackKey(field:string,id:string|null,key:string,version?:string) {
  if (version) {
    return JSON.stringify([field,id,key,version])
  }
  return JSON.stringify([field,id,key])
}

export function clock(value:number) {
  const seconds = Number.isFinite(value) ? Math.floor(Math.max(0,value)) : 0
  const parts = [Math.floor(seconds / 60) % 60,seconds % 60]
  if (seconds >= 3600) {
    parts.unshift(Math.floor(seconds / 3600))
  }
  return parts.map(part=>String(part).padStart(2,'0')).join(':')
}

/** 进度按来源与文件独立存储；片头误触和看完的影片不再续播。 */
export function checkpoint(position:number,duration:number) {
  if (!Number.isFinite(position) || !Number.isFinite(duration) || position<5 || duration<=0 || position>=duration*0.96) {
    return 0
  }
  return Math.floor(position)
}

/** 忽略输入、选项及带组合键的操作，避免播放快捷键抢走表单输入。 */
export function allowsShortcut(tag:string,modified:boolean) {
  return !modified && !['INPUT','SELECT','TEXTAREA','BUTTON'].includes(tag)
}
