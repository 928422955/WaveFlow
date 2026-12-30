import { ref, type Ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { Channel, invoke } from '@tauri-apps/api/core'
import { localSeasons, requestGate, type Indexed, type Item, type Selection, type Source } from '@/shared/media/domain'
import { backgroundFailure } from '@/features/settings/model/settings'
import type { useEpisodeUpdates } from './useEpisodeUpdates'
import type { Catalog } from './useCatalog'

interface IndexContext {
  playing:Ref<Selection|undefined>
  begin:ReturnType<typeof requestGate>
  updates:ReturnType<typeof useEpisodeUpdates>
  invalidate:(id:string)=>void
  completed:(id:string,success:boolean)=>void
  connectionIssue:(source:Source,error:unknown)=>string|undefined
  clearError:()=>void
}

/** 本地和 WebDAV 的索引扫描、分季视图与刮削按同一来源代次更新。 */
export function useLibraryIndex(catalog:Catalog,context:IndexContext) {
  const {active,trail,items,seasons,search,loading,failure,smart,scanning,indexed,grouped,offline,
    saved,deferredSource,invalidateMovies,fail}=catalog
  const {playing,begin,updates,invalidate,completed,connectionIssue}=context
  const {locale}=useI18n()
  const scraping=ref(false)
  const scrapeProgress=ref('')
  const scrapeGate=requestGate()
  const davProgress=ref<[number,number]>([0,0])

  /** 取消尚未发起的远端请求；已经完成的识别仍在本地可用。 */
  function cancelScrape() {
    scrapeGate()
    if (scraping.value) {
      void invoke('metadata_cancel')
    }
    scraping.value=false
    scrapeProgress.value=''
  }

  /** 立即停用旧进度通道；正在等待的目录响应不能覆盖上次完整索引。 */
  function cancelDav() {
    if (active.value?.kind!=='dav' || !scanning.value) {
      return
    }
    begin()
    scanning.value=false
    void invoke('scan_cancel').catch(()=>fail('network'))
  }

  /** 手动与自动扫描共用索引和跳过计数；仅前台扫描展示进度。 */
  function scanIndex(source:Source,notify?:(counts:[number,number])=>void) {
    const remote=source.kind==='dav'
    const progress=remote?new Channel<[number,number]>(notify):undefined
    return invoke<{entries:Indexed[],skipped:number}>(remote?'scan_dav':'scan',{id:source.id,progress,silent:!notify})
  }

  /** 先展示已有索引；未开启自动更新的 WebDAV 只在用户确认或刷新后递归。 */
  async function library(source:Source,refresh=false) {
    if (scanning.value && source.id===active.value?.id) {
      return
    }
    cancelDav()
    deferredSource.value=false
    const remote=source.kind==='dav'
    const reuse=smart.value && active.value?.id===source.id
    const current=begin()
    cancelScrape()
    context.clearError()
    smart.value=true
    active.value=source
    localStorage.setItem('lastSource',source.id)
    loading.value=false
    failure.value=''
    davProgress.value=[0,0]
    if (!reuse) {
      seasons.value=[]
      trail.value=[]
      search.value=''
      items.value=[]
      indexed.value=[]
    }
    try {
      if (!reuse) {
        loading.value=true
        const cache=await invoke<Indexed[]>('indexed',{id:source.id})
        if (!current()) {
          return
        }
        indexed.value=cache
        items.value=grouped.value.listing
        loading.value=false
      }
      if (remote && (!refresh || playing.value)) {
        void enrich(source)
        return
      }
      scanning.value=true
      const result=await scanIndex(source,counts=>{
        if (current()) {
          davProgress.value=counts
        }
      })
      if (current()) {
        completed(source.id,result.skipped===0)
        indexed.value=result.entries
        updates.scan(source.id,result.entries,result.skipped)
        invalidateMovies()
        invalidate(source.id)
        if (result.skipped) {
          backgroundFailure('scan')
        }
        if (remote) {
          offline.value.delete(source.id)
          localStorage.setItem('davIndexed:'+source.id,'true')
        }
        localPage(trail.value)
        void enrich(source)
      }
    } catch (error) {
      if (current() && error!=='cancelled') {
        completed(source.id,false)
        if (remote && connectionIssue(source,error)) {
          return
        }
        if (items.value.length) {
          backgroundFailure('scan')
          return
        }
        fail(error)
      }
    } finally {
      if (current()) {
        loading.value=false
        scanning.value=false
      }
    }
  }

  /** 首次匹配与最终完成各刷新一次，避免每批重传整库和反复重排封面。 */
  async function enrich(source:Source) {
    const valid=scrapeGate()
    const refresh=requestGate()
    let previewed=0

    /** 队列处理期间进入分组则保持当前页面，离开时再应用最新影片列表。 */
    async function syncIndex() {
      const latest=refresh()
      const refreshed=await invoke<Indexed[]>('indexed',{id:source.id})
      if (latest() && valid() && !playing.value) {
        indexed.value=refreshed
        invalidateMovies()
        if (!trail.value.length) {
          items.value=grouped.value.listing
        }
      }
    }

    try {
      const enabled=await invoke<string|null>('metadata_status',{id:source.id})
      if (!valid() || !enabled || playing.value) {
        return
      }
      scraping.value=true
      const language=locale.value==='en'?'en-US':locale.value
      const progress=new Channel<[number,number,number]>()
      progress.onmessage=([done,total,matched])=>{
        if (!valid() || playing.value) {
          return
        }
        scrapeProgress.value=done+' / '+total
        if (matched && !previewed && done<total) {
          previewed=matched
          void syncIndex().catch(()=>{
            if (valid()) {
              backgroundFailure('metadata')
            }
          })
        }
      }
      const completed=await invoke<number>('metadata_refresh',{id:source.id,language,progress})
      if (completed>previewed && valid() && !playing.value) {
        await syncIndex()
      }
    } catch (error) {
      if (valid() && error!=='cancelled') {
        backgroundFailure('metadata')
      }
    } finally {
      if (valid()) {
        scraping.value=false
      }
    }
  }

  /** 将新索引映射到原目录；季号不变时复用路径，避免触发页面滚动重置。 */
  function localView(path:Item[],playFirst=false) {
    const parent=path[0]
    const group=parent && grouped.value.groups.get(parent.key)
    if (!group || !parent.key.startsWith('["show"')) {
      return {trail:group || !path.length?path:[],items:group??grouped.value.listing,seasons:[]}
    }
    const split=localSeasons(group)
    const source=active.value
    const recent=source && !playFirst?saved.value.find(entry=>entry.id===source.id && entry.position && entry.season?.startsWith(parent.key+':')):undefined
    const preferred=recent?.seasonNumber??(source && !playFirst?updates.firstSeason(source.id,parent.key):undefined)
    const season=split.options.find(option=>option.key===path[1]?.key)??split.options.find(option=>Number(option.detail)===preferred)??split.first
    return {trail:season.key===path[1]?.key?path:[parent,season],items:split.groups.get(season.key)??[],seasons:split.options}
  }

  /** 当前页和导航历史使用同一套选季规则。 */
  function localPage(path:Item[],playFirst=false) {
    const page=localView(path,playFirst)
    seasons.value=page.seasons
    trail.value=page.trail
    items.value=page.items
  }

  return {scraping,scrapeProgress,davProgress,cancelScrape,cancelDav,scanIndex,library,enrich,localView,localPage}
}
