import { checkpoint, selectionFor, type Item, type RemoteProgress, type SavedTitle } from './domain'

/** 当前选集和邻集优先，保留最近 12 条历史；后台补查最多 24 项，手动最多 200 项。 */
export function progressBatch(records:SavedTitle[],id:string,cursor=0,manual=false,season:Item[]=[],selected?:string) {
  const unique=new Set<string>()
  const focus=Math.max(0,season.findIndex(item=>item.key===selected))
  for (let offset=0;offset<Math.min(season.length,6);offset++) {
    const item=season[(focus+offset)%season.length]
    if (!item.folder && item.key.startsWith('video:')) {
      unique.add(item.key)
    }
  }
  const fixed=unique.size+12
  for (const entry of records) {
    if (entry.id===id && !entry.pinned && entry.key.startsWith('video:')) {
      unique.add(entry.key)
    }
  }
  if (manual) {
    for (const item of season) {
      if (unique.size>=200) {
        break
      }
      if (!item.folder && item.key.startsWith('video:')) {
        unique.add(item.key)
      }
    }
    return {keys:[...unique].slice(0,200),next:cursor}
  }
  const keys=[...unique].slice(0,200)
  if (keys.length<=24) {
    return {keys,next:0}
  }
  const older=keys.slice(fixed)
  const start=cursor%older.length
  const rotated=older.slice(start).concat(older.slice(0,start))
  const next=(start+24-fixed)%older.length
  return {keys:keys.slice(0,fixed).concat(rotated.slice(0,24-fixed)),next}
}

/** 只在原片一致且远端更新时替换本地记录；无可靠时间时保留本机断点。 */
export function remoteWins(remote:RemoteProgress,local:SavedTitle|undefined,version?:string,multi=false) {
  if (remote.version?remote.version!==version:multi) {
    return false
  }
  if (!remote.finished && remote.position<5) {
    return false
  }
  if (!local) {
    return true
  }
  const margin=local.remoteOnly?0:1
  return Date.parse(remote.updated??'')>1000*((local.updatedAt??0)+margin)
}

/** 服务端可能只上报片尾位置；同版时长也未知时仅采信明确的完播标记。 */
function remoteFinished(remote:RemoteProgress,fallbackDuration=0) {
  const duration=remote.duration||fallbackDuration
  return remote.finished || duration>0 && remote.position>=duration*0.96
}

/** 详情短暂失效或落后时只读沿用已确认的账户位置，不用旧断点覆盖服务器。 */
export function playbackPosition(local:SavedTitle|undefined,cached:SavedTitle|undefined,remote:RemoteProgress|undefined,
  version:string,multi:boolean,legacy=0) {
  const valid=cached?.remoteOnly && cached.version===version &&
    (!local || (cached.updatedAt??0)>(local.updatedAt??0)+1)
  const baseline=valid?cached:local
  if (remote && remoteWins(remote,baseline,version,multi)) {
    return {position:remoteFinished(remote,baseline?.duration)?0:remote.position,remoteUpdated:Date.parse(remote.updated??'')}
  }
  if (valid) {
    const remoteUpdated=(cached.updatedAt??0)*1000
    const finished=remote && remoteFinished(remote,cached.duration)
    const confirmed=remote && (remote.version?remote.version===version:!multi) &&
      Date.parse(remote.updated??'')===remoteUpdated && finished===!!cached.finished &&
      (finished || remote.position===cached.position)
    return {position:cached.finished?0:cached.position,remoteUpdated,unavailable:!confirmed}
  }
  return {position:local?.finished?0:local?.position??legacy}
}

/** 保留每个原片最近一次可靠的读数，缺项或超时不代表已看完。 */
export function rememberProgress(previous:Item[],incoming:Item[]) {
  const newest=new Map<string,Item>()
  for (const item of [...previous,...incoming]) {
    const remote=item.feature?.remote
    if (!remote || item.folder || !remote.finished && remote.position<5) {
      continue
    }
    const token=JSON.stringify([item.key,remote.version??null])
    const prior=newest.get(token)
    if (!prior) {
      newest.set(token,item)
      continue
    }
    if (progressTime(item)<=progressTime(prior)) {
      continue
    }
    const feature=item.feature!
    newest.set(token,{
      ...item,name:item.name||prior.name,detail:item.detail||prior.detail,
      feature:{
        ...feature,seasonKey:feature.seasonKey??prior.feature?.seasonKey,
        seriesName:feature.seriesName??prior.feature?.seriesName,
        seasonNumber:feature.seasonNumber??prior.feature?.seasonNumber,
        remote:{...remote,duration:remote.duration||prior.feature?.remote?.duration||0}
      }
    })
  }
  const sorted=[...newest.values()].sort((left,right)=>progressTime(right)-progressTime(left)).slice(0,200)
  return sorted.length===previous.length && sorted.every((item,index)=>item===previous[index])?previous:sorted
}

/** 服务器时间保留到毫秒，缺失日期排在所有有效记录之后。 */
function progressTime(item:Item) {
  return Date.parse(item.feature?.remote?.updated??'')||0
}

/** 目录与账户进度仅参与展示，保留本机记录中的单集上下文和独立收藏。 */
export function mergeShelf(saved:SavedTitle[],id:string,items:Item[],trail:Item[]) {
  const candidates=items.filter(item=>item.feature?.remote)
  if (!candidates.length) {
    return saved
  }
  let result=saved
  const indices=new Map<string,number>()
  const versions=new Map<string,Set<string>>()
  /** 只有明确的唯一版本能接收缺少版本号的进度。 */
  function trackVersion(key:string,version:string) {
    const known=versions.get(key)??new Set<string>()
    known.add(version)
    versions.set(key,known)
  }
  for (const [index,title] of saved.entries()) {
    if (!title.pinned && title.id===id) {
      indices.set(JSON.stringify([title.key,title.version]),index)
      if (title.version) {
        trackVersion(title.key,title.version)
      }
    }
  }
  for (const item of candidates) {
    if (item.feature?.remote?.version) {
      trackVersion(item.key,item.feature.remote.version)
    }
  }
  for (const item of candidates) {
    const remote=item.feature?.remote
    if (!remote || item.folder) {
      continue
    }
    const known=versions.get(item.key)
    const version=remote.version??(known?.size===1?known.values().next().value:undefined)
    const token=JSON.stringify([item.key,version])
    const index=indices.get(token)
    const local=index===undefined?undefined:result[index]
    const duration=remote.duration||local?.duration
    const multiple=(known?.size??0)>1 || (item.feature?.parts??0)>1
    if (!duration || (!item.name && !local) || !remoteWins(remote,local,version,multiple)) {
      continue
    }
    const season=item.feature?.seasonKey
    const path=!trail.length && season?[{name:'',key:season,folder:true,detail:''}]:trail
    const selection=selectionFor(item,id,path)
    const finished=remoteFinished(remote,duration)
    const entry={...selection,...local,id,version,pinned:false,finished,
      position:finished?0:checkpoint(remote.position,duration),duration,
      updatedAt:progressTime(item)/1000,remoteOnly:true}
    indices.set(token,index??result.length)
    if (result===saved) {
      result=saved.slice()
    }
    result[index??result.length]=entry
  }
  return result===saved?saved:result.sort((left,right)=>(right.updatedAt??0)-(left.updatedAt??0))
}
