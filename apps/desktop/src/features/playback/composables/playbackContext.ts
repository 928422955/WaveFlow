import { inject, type InjectionKey } from 'vue'
import type { usePlaybackSession } from './usePlaybackSession'

type Panels=ReturnType<typeof usePlaybackSession>['panels']

export const playerContextKey:InjectionKey<Panels>=Symbol('playback')

/** 只查找当前播放器实例，避免面板跨影片或窗口复用陈旧引用。 */
export function usePlaybackUi<Key extends keyof Panels>(key:Key):Panels[Key] {
  const ui=inject(playerContextKey)
  if (!ui) {
    throw new Error('Missing playback session')
  }
  return ui[key]
}
