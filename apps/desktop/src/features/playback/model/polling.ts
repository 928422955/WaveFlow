export interface SnapshotPoll {
  loaded:boolean
  opening:boolean
  waiting:boolean
  hidden:boolean
  nearEnd:boolean
}

/** 片尾仍保持逐档采样，避免预取和连播倒计时晚于真实结束。 */
export function nearEnd(snapshot:{duration:number;position:number}) {
  if (!(snapshot.duration>0)) {
    return true
  }
  return snapshot.duration-snapshot.position<=30
}

/** 控制栏收起后降低状态采样频率，定位与开片继续保持快速轮询。 */
export function snapshotInterval(state:SnapshotPoll) {
  if (!state.loaded || state.opening) {
    return 16
  }
  if (state.waiting) {
    return 50
  }
  if (!state.hidden || state.nearEnd) {
    return 250
  }
  return 1000
}
