import { invoke } from '@tauri-apps/api/core'
import { computed, shallowReactive, shallowRef, watch } from 'vue'
import type { DesktopWorkspace } from '@/desktop/useDesktopWorkspace'
import { isMediaServer, type Item } from '@/shared/media/domain'
import { backgroundFailure } from '@/features/settings/model/settings'
import { directorySlice, directoryWindow } from '../model/directoryPages'
import { collection } from '../model/collections'
import { folderEvidence, folderHint, identifyShow, seasonChoices, type SeasonLink } from '../model/seasonFolders'

type Override={key:string,name:string,showKey:string,title:string,season:number}
type Status='busy'|'failed'|'unknown'

async function findEntries(root:Item[],section:'shows'|'folders',term='') {
  if (directoryWindow(root)) {
    return directorySlice(root,{section,term})
  }
  const search=term.toLowerCase()
  return collection(root,section).filter(entry=>entry.name.toLowerCase().includes(search))
}

function readOverrides(scope:string) {
  try {
    const stored:Override[]=JSON.parse(localStorage.getItem(scope)??'[]')
    return stored.filter(entry=>entry.key.startsWith('folder:') && entry.showKey.startsWith('series:') &&
      typeof entry.name==='string' && typeof entry.title==='string' &&
      Number.isInteger(entry.season) && entry.season>0 && entry.season<=999)
  } catch {
    backgroundFailure('scan')
    return []
  }
}

export function useServerFolders(workspace:DesktopWorkspace) {
  const {active,items,trail,section,disconnected,needsLogin,foreground,directoryCache,seasons}=workspace
  const links=shallowReactive(new Map<string,SeasonLink>())
  const status=shallowReactive(new Map<string,Status>())
  const overrides=shallowRef<Override[]>([])
  const editing=shallowRef<Item>()
  const library=computed(()=>{
    const source=active.value
    const parent=trail.value[0]
    if (!source || !isMediaServer(source.kind) || !parent?.key.startsWith('folder:') || needsLogin.value) {
      return
    }
    return JSON.stringify(['seasonFolders',source.id,parent.key])
  })
  const root=computed(()=>{
    if (!library.value) {
      return
    }
    return trail.value.length===1?items.value:directoryCache.get(active.value!.id+':'+trail.value[0].key)
  })
  const choices=computed(()=>{
    const show=trail.value.at(-2)
    if (!show?.key.startsWith('series:') || !seasons.value.length) {
      return seasons.value
    }
    return seasonChoices(seasons.value,[...links.values()],show)
  })
  const tasks=new Map<string,symbol>()

  function manual(folder:Item) {
    return overrides.value.find(entry=>entry.key===folder.key && entry.name===folder.name)
  }

  function save(folder:Item,show?:Item,season=0) {
    if (!library.value || section.value!=='folders' || trail.value.length!==1) {
      return false
    }
    const next=overrides.value.filter(entry=>entry.key!==folder.key)
    if (show) {
      if (!show.key.startsWith('series:') || !Number.isInteger(season) || season<1 || season>999) {
        return false
      }
      next.push({key:folder.key,name:folder.name,showKey:show.key,title:show.name,season})
    }
    try {
      localStorage.setItem(library.value,JSON.stringify(next))
    } catch {
      workspace.fail('storage')
      return false
    }
    tasks.delete(folder.key)
    status.delete(folder.key)
    overrides.value=next
    if (show) {
      links.set(folder.key,{folder,show,season})
      return true
    }
    links.delete(folder.key)
    if (folderHint(folder.name)) {
      void inspect(folder,true)
    }
    return true
  }

  async function search(term:string) {
    const current=root.value
    if (!current) {
      return []
    }
    const matches=await findEntries(current,'shows',term.trim())
    return current===root.value?matches.slice(0,128):[]
  }

  async function inspect(folder:Item,requested=false) {
    const id=active.value?.id
    const current=root.value
    if (!id || !current || manual(folder) || tasks.has(folder.key) || disconnected.value) {
      return
    }
    const token=Symbol()
    tasks.set(folder.key,token)
    const valid=()=>tasks.get(folder.key)===token && root.value===current && id===active.value?.id
    status.set(folder.key,'busy')
    try {
      const entries=await invoke<Item[]>('inspect_season_folder',{id,key:folder.key})
      if (!valid()) {
        return
      }
      const evidence=folderEvidence(folder,entries,trail.value[0])
      const candidates=evidence?await findEntries(current,'shows',evidence.title):[]
      if (!valid()) {
        return
      }
      const count=directoryWindow(candidates)?.total??candidates.length
      const show=evidence && (evidence.key || count===candidates.length)?identifyShow(evidence,candidates):undefined
      if (requested) {
        directoryCache.delete(id+':'+folder.key)
      }
      if (show && evidence) {
        links.set(folder.key,{folder,show,season:evidence.season})
        status.delete(folder.key)
        return
      }
      links.delete(folder.key)
      status.set(folder.key,'unknown')
    } catch (error) {
      if (valid()) {
        status.set(folder.key,'failed')
        if (error!=='cancelled') {
          backgroundFailure('scan')
        }
      }
    } finally {
      if (valid()) {
        tasks.delete(folder.key)
      }
    }
  }

  watch([library,root],([scope,current],_,cleanup)=>{
    links.clear()
    status.clear()
    tasks.clear()
    editing.value=undefined
    overrides.value=[]
    if (!scope || !current?.length) {
      return
    }
    let valid=true
    cleanup(()=>{
      valid=false
      tasks.clear()
    })
    overrides.value=readOverrides(scope)
    async function restore(entries:Item[]) {
      for (const entry of overrides.value) {
        const folders=await findEntries(entries,'folders',entry.name)
        const folder=folders.find(item=>item.key===entry.key && item.name===entry.name)
        if (!valid) {
          return
        }
        if (!folder) {
          continue
        }
        const shows=await findEntries(entries,'shows',entry.title)
        const show=shows.find(item=>item.key===entry.showKey && item.name===entry.title)
        if (valid && show && manual(folder)===entry) {
          links.set(folder.key,{folder,show,season:entry.season})
        }
      }
    }
    void restore(current).catch(()=>backgroundFailure('scan'))
  },{immediate:true})

  watch([root,foreground,disconnected,workspace.loading,workspace.unified,library],([current,playing,offline,loading,unified],_,cleanup)=>{
    if (!current?.length || playing || offline || loading || unified ||
        directoryWindow(current) && current.some(entry=>!entry.folder) && !current.some(entry=>entry.key.startsWith('folder:'))) {
      return
    }
    let valid=true
    async function scan(entries:Item[]) {
      const folders=await findEntries(entries,'folders')
      const candidates=folders.filter(item=>folderHint(item.name)).slice(0,12)
      for (const folder of candidates) {
        if (!valid) {
          return
        }
        if (!links.has(folder.key) && !status.has(folder.key)) {
          await inspect(folder)
        }
      }
    }
    const timer=window.setTimeout(()=>void scan(current).catch(()=>backgroundFailure('scan')),300)
    cleanup(()=>{
      valid=false
      window.clearTimeout(timer)
    })
  },{immediate:true})

  return {links,status,choices,manual,editing,save,search,inspect}
}
