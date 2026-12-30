import { invoke } from '@tauri-apps/api/core'
import { groupMedia, restoredEpisodes, type Indexed, type Item, type SavedTitle, type Selection } from '@/shared/media/domain'
import { clearHistory, personalShelf, saveFavorites, saveTitle } from '@/shared/media/history'
import { favoriteFor, fileKey } from '@/features/library/model/movieGroups'
import type { DesktopWorkspace } from './useDesktopWorkspace'

/** 维护本地收藏、播放历史与从断点恢复的队列。 */
export function usePersonalShelf(workspace:DesktopWorkspace) {
  const {
    sources,saved,accountProgress,shelfReady,movies,filmQueue,fail,queueGate,erase,playing,stopChecking,
    restoredQueue,shelfGate,progressCursors,progressGate
  }=workspace

  /** 只读取近期断点和收藏；单个来源离线时不影响其他来源的恢复。 */
  async function refreshShelf() {
    const current=shelfGate()
    try {
      const entries=await personalShelf()
      if (current()) {
        const ids=new Set(sources.value.map(source=>source.id))
        saved.value=entries.filter(entry=>ids.has(entry.id))
        shelfReady.value=true
      }
    } catch {
      if (current()) {
        fail('storage')
      }
    }
  }

  /** 本机收藏与观看记录独立，取消其中一种不会移除另一种。 */
  async function updateShelf(title:SavedTitle,remove:boolean) {
    try {
      if (title.pinned && sources.value.length>1) {
        await movies.load()
        const work=movies.byFile.value.get(fileKey(title.id,title.key))
        await saveFavorites(work?work.copies.map(favoriteFor):[title],remove)
      } else {
        await saveTitle(title,remove)
      }
      await refreshShelf()
    } catch {
      fail('storage')
    }
  }

  /** 只有用户确认后才批量清除本机历史，保留所有收藏。 */
  async function eraseHistory() {
    erase.value?.close()
    try {
      progressGate()
      stopChecking()
      await clearHistory()
      accountProgress.clear()
      progressCursors.clear()
      await refreshShelf()
    } catch {
      fail('storage')
    }
  }

  /** 直接播放记录对应的版本，再异步恢复同季队列，失败只影响上下集。 */
  async function openSaved(title:Selection) {
    const current=queueGate()
    restoredQueue.value=filmQueue(title)??[title]
    playing.value=title
    const season=title.season
    if (!season || !title.id) {
      return
    }
    try {
      const remote=season.startsWith('season:')
      const key=remote?season:season.slice(0,season.lastIndexOf(':'))
      const entries=remote?await invoke<Item[]>('browse',{id:title.id,key})
        :groupMedia(await invoke<Indexed[]>('indexed',{id:title.id})).groups.get(key)??[]
      if (!current()) {
        return
      }
      restoredQueue.value=restoredEpisodes(title,entries)
    } catch {
      return
    }
  }

  return {refreshShelf,updateShelf,eraseHistory,openSaved}
}
