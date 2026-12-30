import { ref, type Ref } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import type LibraryDialog from '../components/LibraryDialog.vue'
import type { Indexed, Item, Source, groupMedia } from '@/shared/media/domain'

interface MetadataContext {
  active:Ref<Source|undefined>
  indexed:Ref<Indexed[]>
  smart:Ref<boolean>
  trail:Ref<Item[]>
  grouped:Ref<ReturnType<typeof groupMedia>>
  cancelScrape:()=>void
  invalidateMovies:()=>void
  invalidate:(id:string)=>void
  localPage:(path:Item[])=>void
  enrich:(source:Source)=>Promise<void>
  enableLibrary:(source:Source)=>unknown
}

/** 管理片名修正和元数据授权；始终以打开对话框时的来源为准。 */
export function useMetadata(context:MetadataContext) {
  const {active,indexed,smart,trail,grouped,cancelScrape,invalidateMovies,invalidate,localPage,enrich,enableLibrary}=context
  const correction=ref<InstanceType<typeof LibraryDialog>>()
  const editing=ref<Indexed>()
  const editName=ref('')
  const editYear=ref<number|''>('')
  const editError=ref('')
  const correcting=ref(false)
  const metadata=ref<InstanceType<typeof LibraryDialog>>()
  const metadataKey=ref('')
  const metadataSource=ref('')
  const metadataSaving=ref(false)
  const metadataEnabled=ref(false)
  const metadataProvider=ref<'tmdb'|'bangumi'>('tmdb')
  const metadataError=ref('')

  /** 只允许修正当前智能片库中的真实文件，不让虚拟分组名变成媒体键。 */
  function editTitle(item:Item) {
    const entry=indexed.value.find(record=>record.item.key===item.key)
    if (!entry || !smart.value || item.folder) {
      return
    }
    editing.value=entry
    editName.value=entry.title
    editYear.value=entry.year??''
    editError.value=''
    correction.value?.showModal()
  }

  /** 修正只写应用数据库，重新聚合后回到包含该文件的分组；撤销时恢复磁盘识别。 */
  async function saveCorrection(reset=false) {
    const source=active.value
    const entry=editing.value
    if (correcting.value || !source || !entry || !smart.value) {
      return
    }
    correcting.value=true
    editError.value=''
    cancelScrape()
    try {
      const key=entry.item.key
      await invoke('correct_title',{id:source.id,key,title:reset?null:editName.value.trim(),year:reset?null:editYear.value||null})
      const refreshed=await invoke<Indexed[]>('indexed',{id:source.id})
      if (source.id!==active.value?.id || !smart.value) {
        return
      }
      indexed.value=refreshed
      invalidateMovies()
      invalidate(source.id)
      const parent=trail.value.length?grouped.value.listing.find(group=>group.folder && grouped.value.groups.get(group.key)?.some(file=>file.key===key)):undefined
      localPage(parent?[parent,...trail.value.slice(1)]:[])
      correction.value?.close()
      void enrich(source)
    } catch (error) {
      editError.value=error==='invalid'?'error.invalid':'error.storage'
    } finally {
      correcting.value=false
    }
  }

  /** 显示当前来源授权状态，不回填已保存的密钥。 */
  async function showMetadata(source:Source) {
    const provider=await invoke<'tmdb'|'bangumi'|null>('metadata_status',{id:source.id})
    if (active.value?.id!==source.id) {
      return
    }
    metadataEnabled.value=!!provider
    metadataSource.value=source.id
    metadataProvider.value=provider??'tmdb'
    metadataError.value=''
    metadataKey.value=''
    metadata.value?.showModal()
  }

  /** 保存后刷新当前来源；失败时保持片库可用并允许修正密钥。 */
  async function configureMetadata() {
    const source=active.value
    if (!source || source.id!==metadataSource.value || metadataSaving.value) {
      return
    }
    metadataSaving.value=true
    try {
      const provider=metadataEnabled.value?null:metadataProvider.value
      await invoke('metadata_configure',{id:source.id,provider,token:provider==='tmdb'?metadataKey.value:''})
      if (source.id!==active.value?.id || metadataSource.value!==source.id) {
        return
      }
      metadata.value?.close()
      metadataError.value=''
      if (metadataEnabled.value) {
        cancelScrape()
        return
      }
      await enableLibrary(source)
    } catch {
      metadataError.value=metadataProvider.value==='bangumi'?'bangumiFailed':'metadataFailed'
    } finally {
      metadataSaving.value=false
      metadataKey.value=''
    }
  }

  return {correction,editing,editName,editYear,editError,correcting,metadata,metadataKey,metadataSource,metadataSaving,
    metadataEnabled,metadataProvider,metadataError,editTitle,saveCorrection,showMetadata,configureMetadata}
}
