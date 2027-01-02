import { Channel,invoke } from '@tauri-apps/api/core'
import { computed, provide, shallowReactive } from 'vue'
import { directoryReads, reconcileDirectory } from '@/features/library/model/directoryRefresh'
import { bindDirectory,takeProgress,type DirectoryPage } from '@/features/library/model/directoryPages'
import { rememberProgress } from '@/shared/media/progress'
import { seasonEntry } from '@/features/library/model/seasonFolders'
import { isMediaServer, isSpecialSeason, episodeOrder, type Source, type Item } from '@/shared/media/domain'
import type { DesktopWorkspace } from './useDesktopWorkspace'

/** 按来源缓存目录和季信息，只让当前请求更新可见列表。 */
export function useDirectoryBrowser(workspace:DesktopWorkspace,choose:(item:Item)=>void) {
  const {
    active,trail,singleLibrary,seasons,items,search,loading,failure,accountProgress,shelf,offline,expired,
    deferredSource,disconnected,smart,scanning,indexed,invalidateMovies,filtered,fail,directoryCache,updates,
    stopChecking,past,future,begin,cancelScrape,cancelDav,metadataError,invalidate,detail,foreground:playing
  }=workspace
  const read=directoryReads(async(id,key,show)=>{
    let timer:number|undefined
    let pending=true
    const preview=show?new Channel<Item[]>(entries=>{
      if (pending) {
        timer=window.setTimeout(()=>show(entries),500)
      }
    }):undefined
    try {
      return bindDirectory(id,key,await invoke<Item[]|DirectoryPage>(preview?'browse_first':'browse',{id,key,request:crypto.randomUUID(),preview}))
    } finally {
      pending=false
      window.clearTimeout(timer)
    }
  })

  /** 读取普通快照或按页索引；本地读取失败仍可回到首次联网加载。 */
  async function snapshot(id:string,key:string) {
    const data=await invoke<Item[]|DirectoryPage|null>('directory_snapshot',{id,key}).catch(()=>null)
    return data?bindDirectory(id,key,data):undefined
  }

  /** 仅在当前请求有效时接纳分页目录随附的真实进度，沿用版本和时间裁决。 */
  function mergeDirectory(id:string,cached:Item[]|undefined,incoming:Item[]) {
    const records=takeProgress(incoming)
    if (records) {
      accountProgress.set(id,rememberProgress(accountProgress.get(id)??[],records))
    }
    return reconcileDirectory(cached,incoming)
  }
  const verified=new WeakMap<Item[],number>()
  const refreshing=shallowReactive(new Map<string,Item[]>())
  provide('offlineSources',computed(()=>new Set([...offline.value,...expired.value,
    ...Array.from(refreshing.keys(),token=>token.split(':',1)[0])])))

  /** 只从已核对的季目录补充账户断点；无需整库续播接口或额外单片请求。 */
  function rememberSeason(id:string,key:string,entries:Item[]) {
    const watched:Item[]=[]
    for (const item of entries) {
      const remote=item.feature?.remote
      if (!remote || !item.feature || !remote.finished && remote.position<5) {
        continue
      }
      watched.push({...item,feature:{...item.feature,seasonKey:key}})
    }
    if (watched.length) {
      accountProgress.set(id,rememberProgress(accountProgress.get(id)??[],watched))
    }
  }

  /** 更新同来源同一季的内存目录和历史快照，不改变滚动位置或导航栈。 */
  function publishSeason(id:string,key:string,result:Item[]) {
    rememberSeason(id,key,result)
    cacheDirectory(id,key,result)
    for (const page of [...past.value,...future.value]) {
      if (page.source.id===id && page.trail.at(-1)?.key===key) {
        page.items=result
      }
    }
    if (active.value?.id===id && trail.value.at(-1)?.key===key) {
      items.value=result
    }
  }

  /** 浏览过的目录最多保留二十四个，刷新同一键时不挤掉其他目录。 */
  function cacheDirectory(id:string,key:string,result:Item[],live=true) {
    if (live) {
      verified.set(result,Date.now())
    }
    const token=id+':'+key
    directoryCache.delete(token)
    if (directoryCache.size>=24) {
      directoryCache.delete(directoryCache.keys().next().value!)
    }
    directoryCache.set(token,result)
  }

  /** 只替换仍引用同一份目录的历史页，避免后退时重放临时预览或过期的分页游标。 */
  function replaceHistory(id:string,previous:Item[],result:Item[]) {
    for (const page of [...past.value,...future.value]) {
      if (page.source.id===id && page.items===previous) {
        page.items=result
      }
    }
  }

  /** 前台刷新优先，避免后台批次覆盖新打开的目录。 */
  async function directory(source:Source,key:string,current:()=>boolean,manual=false) {
    stopChecking()
    if (manual) {
      refreshing.delete(source.id+':'+key)
    }
    let partial:Item[]|undefined
    const cold=!manual && isMediaServer(source.kind) && key.startsWith('folder:') && !items.value.length
    const showingPreview=()=>partial && active.value?.id===source.id && items.value===partial && trail.value.at(-1)?.key===key
    const incoming=await read(source.id,key,manual,cold?entries=>{
      if (current() && active.value?.id===source.id && !expired.value.has(source.id)) {
        partial=entries
        items.value=entries
        loading.value=false
      }
    }:undefined).catch(error=>{
      if (partial && error!=='cancelled' && workspace.sources.value.some(entry=>entry.id===source.id)) {
        replaceHistory(source.id,partial,[])
        if (showingPreview()) {
          items.value=[]
        }
        if (!current()) {
          connectionIssue(source,error)
        }
      }
      throw error
    })
    const restored=showingPreview()
    if ((!current() && !partial) || expired.value.has(source.id) ||
        !workspace.sources.value.some(entry=>entry.id===source.id)) {
      throw 'cancelled'
    }
    const cached=directoryCache.get(source.id+':'+key)
    const result=mergeDirectory(source.id,cached,incoming)
    if (result!==cached && !key.startsWith('season:') && !key.startsWith('series:')) {
      invalidateMovies()
    }
    if (cached && result!==cached) {
      replaceHistory(source.id,cached,result)
    }
    if (partial) {
      replaceHistory(source.id,partial,result)
      if (restored) {
        items.value=result
      }
    }
    if (active.value?.id===source.id && (current() || restored)) {
      offline.value.delete(source.id)
      expired.value.delete(source.id)
      cacheDirectory(source.id,key,result)
      const season=trail.value.at(-1)
      if (season?.key===key && key.startsWith('season:') && isMediaServer(source.kind)) {
        if (updates.visit(source.id,season,result)!==undefined) {
          rememberSeason(source.id,key,result)
        }
      }
    }
    return result
  }

  /** 连接问题归属于当前来源；鉴权拒绝时不从磁盘恢复受限目录。 */
  function connectionIssue(source:Source,error:unknown) {
    if (isMediaServer(source.kind) && (error==='auth' || error==='credentials')) {
      expired.value.add(source.id)
      offline.value.delete(source.id)
      invalidate(source.id)
      if (active.value?.id===source.id) {
        items.value=[]
      }
      return 'login'
    }
    if (error==='network' || error==='server') {
      offline.value.add(source.id)
      expired.value.delete(source.id)
      return 'offline'
    }
  }

  /** 读到本地结果即可浏览。后台任务仅能替换自己启动时的缓存，不改变当前路由。 */
  async function revalidate(source:Source,key:string,previous:Item[],single:boolean) {
    const id=source.id
    const token=id+':'+key
    if (refreshing.get(token)===previous || Date.now()-(verified.get(previous)??0)<60000) {
      return
    }
    refreshing.set(token,previous)
    const valid=()=>refreshing.get(token)===previous && directoryCache.get(token)===previous && !expired.value.has(id)
    const showing=()=>active.value?.id===id && items.value===previous && (trail.value.at(-1)?.key??'')===key
    try {
      if (single) {
        const root=await read(id,'')
        if (!valid()) {
          return
        }
        cacheDirectory(id,'',root)
        if (root.length!==1 || root[0].key!==key) {
          directoryCache.delete(token)
          if (showing() && !detail.value && !playing.value) {
            await browse(source,[],true)
          }
          return
        }
      }
      const incoming=await read(id,key)
      if (!valid()) {
        return
      }
      const result=mergeDirectory(id,previous,incoming)
      cacheDirectory(id,key,result)
      offline.value.delete(id)
      if (result===previous) {
        return
      }
      invalidateMovies()
      replaceHistory(id,previous,result)
      if (showing()) {
        if (!key && result.length===1 && result[0].folder && !detail.value && !playing.value) {
          await browse(source,[],true)
          return
        }
        items.value=result
      }
    } catch (error) {
      if (valid()) {
        connectionIssue(source,error)
      }
    } finally {
      if (refreshing.get(token)===previous) {
        refreshing.delete(token)
      }
    }
  }

  /** 切换来源立即清空旧列表，忽略较慢来源迟到的响应。 */
  async function browse(source:Source,path:Item[],enterOnlyLibrary=false,playFirst=false,snapshotOnly=false,preferredSeason?:number) {
    const current=begin()
    const id=source.id
    const media=isMediaServer(source.kind)
    if (enterOnlyLibrary && media && !path.length && active.value && active.value.id!==id && !expired.value.has(id)) {
      const revision=workspace.revision()
      const valid=()=>current() && workspace.revision()===revision && !expired.value.has(id) &&
        workspace.sources.value.some(entry=>entry.id===id)
      const root=directoryCache.get(id+':')??await snapshot(id,'')
      if (!valid()) {
        return
      }
      if (root?.length && !directoryCache.has(id+':')) {
        cacheDirectory(id,'',root,false)
      }
      if (root?.length===1 && root[0].folder && !directoryCache.has(id+':'+root[0].key)) {
        const key=root[0].key
        const local=await snapshot(id,key)
        if (!valid()) {
          return
        }
        if (local?.length && !directoryCache.has(id+':'+key)) {
          cacheDirectory(id,key,local,false)
        }
      }
    }
    deferredSource.value=false
    cancelDav()
    cancelScrape()
    metadataError.value=''
    smart.value=false
    scanning.value=false
    indexed.value=[]
    active.value=source
    localStorage.setItem('lastSource',source.id)
    search.value=''
    trail.value=path
    if (!path.length) {
      singleLibrary.value=false
    }
    if (!seasonEntry(path)) {
      seasons.value=[]
    }
    const key=path.at(-1)?.key??''
    const blocked=media && expired.value.has(source.id)
    const cached=blocked?undefined:directoryCache.get(source.id+':'+key)
    items.value=cached??[]
    loading.value=!cached
    failure.value=''
    try {
      if (blocked) {
        return
      }
      let result=cached
      const localFirst=media && !snapshotOnly && !playFirst && (!key || key.startsWith('folder:'))
      if (!result && localFirst) {
        const local=await snapshot(source.id,key)
        if (!current() || expired.value.has(source.id)) {
          return
        }
        if (local?.length) {
          result=local
          cacheDirectory(source.id,key,local,false)
        }
      }
      if (!result && snapshotOnly) {
        result=await snapshot(source.id,key)??[]
      }
      if (!result) {
        try {
          result=await directory(source,key,current)
        } catch (error) {
          if (!current()) {
            return
          }
          const issue=connectionIssue(source,error)
          if (!issue) {
            throw error
          }
          if (issue==='login') {
            return
          }
          result=await snapshot(source.id,key)??[]
        }
      }
      if (current() && enterOnlyLibrary && isMediaServer(source.kind) && result.length===1 && result[0].folder) {
        singleLibrary.value=true
        await browse(source,[result[0]],false,false,disconnected.value)
        return
      }
      if (current()) {
        if (path.at(-1)?.key.startsWith('series:') && result.length && result.every(item=>item.key.startsWith('season:'))) {
          seasons.value=episodeOrder(result)
          const recent=shelf.value.find(entry=>entry.id===source.id && entry.position && seasons.value.some(item=>item.key===entry.season))
          const matched=seasons.value.find(item=>/^#?\d+$/.test(item.detail) && Number(item.detail.replace(/^#/,''))===preferredSeason)
          const updated=playFirst?undefined:updates.firstSeason(source.id,key)
          const first=matched??seasons.value.find(item=>!playFirst && item.key===recent?.season)??
            seasons.value.find(item=>Number(item.detail.replace(/^#/,''))===updated)??seasons.value.find(item=>!isSpecialSeason(item))??seasons.value[0]
          await browse(source,[...path,first],false,playFirst,disconnected.value)
          return
        }
        items.value=result
        if (localFirst) {
          void revalidate(source,key,result,singleLibrary.value && path.length===1)
        }
        if (playFirst && filtered.value[0] && !filtered.value[0].folder) {
          choose(filtered.value[0])
        }
      }
    } catch (error) {
      if (current()) {
        fail(error)
      }
    } finally {
      if (current()) {
        loading.value=false
      }
    }
  }

  return {publishSeason,cacheDirectory,directory,connectionIssue,browse}
}
