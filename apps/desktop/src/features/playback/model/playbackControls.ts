import type { Snapshot } from '@/shared/media/domain'
import { serialValue } from './playbackTools'

export type PictureControl='brightness'|'contrast'|'saturation'
export type PlaybackControl=PictureControl|'volume'|'speed'|'mute'|'pause'|'subEnabled'|'audioDelay'|'delay'

/** 每次打开媒体都创建新队列，不让旧会话的指令或快照参与当前播放。 */
export function createPlaybackControls(write:(type:PlaybackControl,value:number|boolean)=>Promise<void>,
  confirmed?:(type:PlaybackControl,value:number|boolean)=>void) {
  /** 连续调整只提交最新的数值目标。 */
  function numeric(type:PlaybackControl) {
    return serialValue<number>(value=>write(type,value),value=>confirmed?.(type,value))
  }

  /** 开关传绝对状态而非切换命令，快速连按后结果可预测。 */
  function toggle(type:PlaybackControl) {
    return serialValue<boolean>(value=>write(type,value),value=>confirmed?.(type,value))
  }

  const queues={
    volume:numeric('volume'),speed:numeric('speed'),audioDelay:numeric('audioDelay'),delay:numeric('delay'),
    mute:toggle('mute'),pause:toggle('pause'),subEnabled:toggle('subEnabled'),
    brightness:numeric('brightness'),contrast:numeric('contrast'),saturation:numeric('saturation')
  }

  /** 在原生快照请求发出前，分别记下会被轮询覆盖的各控件序号。 */
  function capture() {
    return {
      volume:queues.volume.serial,speed:queues.speed.serial,audioDelay:queues.audioDelay.serial,
      delay:queues.delay.serial,mute:queues.mute.serial,pause:queues.pause.serial,subEnabled:queues.subEnabled.serial
    }
  }

  /** 校正先于断流恢复、定位确认和界面发布，其他字段始终取原生值。 */
  function reconcile(start:ReturnType<typeof capture>,snap:Snapshot,shown:Snapshot=snap) {
    snap.volume=queues.volume.read(start.volume,snap.volume,shown.volume)
    snap.speed=queues.speed.read(start.speed,snap.speed,shown.speed)
    snap.audioDelay=queues.audioDelay.read(start.audioDelay,snap.audioDelay,shown.audioDelay)
    snap.subDelay=queues.delay.read(start.delay,snap.subDelay,shown.subDelay)
    snap.muted=queues.mute.read(start.mute,snap.muted,shown.muted)
    snap.paused=queues.pause.read(start.pause,snap.paused,shown.paused)
    snap.subEnabled=queues.subEnabled.read(start.subEnabled,snap.subEnabled,shown.subEnabled)
  }

  return {queues,capture,reconcile}
}
