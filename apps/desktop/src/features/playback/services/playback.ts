import { invoke, type Channel } from '@tauri-apps/api/core'
import type { CachedSubtitle, Snapshot, SourceSubtitle, Version } from '@/shared/media/domain'
import type { SubtitleHit, subtitleIdentity } from '@/features/subtitles/model/subtitleSearch'
import type { PlaybackClock } from '../model/session'
import type { Quality } from '../model/autoQuality'
import type { Chapter, Segment } from '../model/segments'

type Session={generation:number}
type Request<Args,Reply=void>={
  args:{[Key in keyof Args]:Args[Key]}
  reply:Reply
}
type Surface={left:number;top:number;width:number;height:number}
type Control=
  | (Session & {action:{type:string;value?:unknown};restore?:boolean})
  | {action:{type:'stop'};generation?:number}
type Play={
  id:string|null
  key:string
  version:string|null
  hold:boolean
  preparedFor?:[number,Quality]
  bufferMib:number
}

interface PlaybackProtocol {
  play:Request<Play,[number,Version[],boolean]>
  control:Request<Control,PlaybackClock|null>
  surface:Request<{bounds:Surface|null}>
  snapshot:Request<{details:boolean;syncGeneration?:number;seeked:boolean},Snapshot>
  system_media:Request<Session & {
    title:string;paused:boolean;previous:boolean;next:boolean;events:Channel<string>
  }>
  retire_progress:Request<Session & {resumeUnavailable?:boolean}>
  chapters:Request<Session,Chapter[]>
  media_segments:Request<Session & {community:boolean;local:boolean},Segment[]>
  audio_devices:Request<Session,[string,[string,string][]]>
  capture_frame:Request<Session>
  quality_choices:Request<Session,Quality[]>
  prepare_quality:Request<Session & {quality:Quality;stereo:boolean;sdr:boolean}>
  source_subtitles:Request<Session,SourceSubtitle[]>
  source_subtitle_apply:Request<Session & {index:number;automatic:boolean;secondary:boolean},number>
  attach:Request<Session & {path:string;restore?:boolean},number>
  original_title:Request<Session,string>
  public_subtitles:Request<Session & Pick<ReturnType<typeof subtitleIdentity>,'query'|'episode'> & {
    provider:'xunlei'
  },[string,SubtitleHit[],boolean]>
  subtitle_apply:Request<Session & CachedSubtitle & {cachedOnly?:boolean;automatic?:boolean},[number,number]>
  cancel_auto_subtitle:Request<Session>
  subtitle_calibrate:Request<Session & {track:number;language:string;edit:'reset'}>
}

/** 约束每个 IPC 命令的参数与响应；重试、提示和过期响应由发起操作的会话处理。 */
export function playbackRequest<Command extends keyof PlaybackProtocol>(
  command:Command,args:PlaybackProtocol[Command]['args']
) {
  return invoke<PlaybackProtocol[Command]['reply']>(command,args)
}
