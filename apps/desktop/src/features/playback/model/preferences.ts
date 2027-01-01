import type { Selection } from '@/shared/media/domain'

export type Preference='preferredAudio'|'preferredSub'|'speed'
export type Scope='global'|'source'|'series'|'file'

/** 自动选轨失败只尝试恢复当前片源的原轨，不写偏好，不因音轨失效阻止播放。 */
export async function restoreAudio(target:number|undefined,original:number|undefined,select:(id:number)=>Promise<void>) {
  if (target===undefined || target===original) {
    return
  }
  try {
    await select(target)
  } catch (error) {
    if (error==='cancelled' || original===undefined) {
      return
    }
    await select(original).catch(()=>{})
  }
}

/** 剧集按来源和作品标识共享偏好，不按展示标题合并，也不跨来源复用轨道编号。 */
export function preferenceScopes(item:Selection,version?:string) {
  const scopes=new Map<Scope,string[]>()
  scopes.set('global',[])
  if (item.id) {
    scopes.set('source',[item.id])
    const season=item.season
    if (season && item.episode!==undefined) {
      const series=season.slice(0,season.lastIndexOf(':'))
      if (/^season:[^:]+$/.test(series) || series.startsWith('["show"')) {
        scopes.set('series',[item.id,series])
      }
    }
  }
  scopes.set('file',[item.id??'',item.key,version??''])
  return scopes
}

/** 保留旧版全局键，其余档位在来源移除时由现有清理逻辑回收。 */
export function preferenceKey(scopes:Map<Scope,string[]>,scope:Scope,field:Preference|'audioProfile'|'picture') {
  const parts=scopes.get(scope)
  if (!parts) {
    throw new Error('invalid scope')
  }
  return scope==='global'?field:JSON.stringify([field,parts[0],scope,...parts.slice(1)])
}

/** 从当前文件向全局查找有效设置，忽略损坏值。 */
export function readPreference(storage:Pick<Storage,'getItem'>,scopes:Map<Scope,string[]>,field:Preference) {
  for (const scope of [...scopes.keys()].reverse()) {
    const value=storage.getItem(preferenceKey(scopes,scope,field))
    if (!value) {
      continue
    }
    if (field==='speed') {
      if (Number(value)>=0.5 && Number(value)<=2) {
        return value
      }
      continue
    }
    if (scope==='series' && field==='preferredAudio' && value==='follow') {
      return value
    }
    const valid=['zh','en','ja','ko',...(field==='preferredSub'?['zh-Hant','off']:['original'])]
    if (valid.includes(value)) {
      return value
    }
  }
}
