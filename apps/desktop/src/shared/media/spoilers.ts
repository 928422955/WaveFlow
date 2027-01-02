import { ref, watch } from 'vue'
import { remoteWins } from './progress'
import type { Card, Item, SavedTitle, Selection } from './types'

export const hideSpoilers=ref(typeof window!=='undefined' && window.localStorage.getItem('hideSpoilers')==='on')
watch(hideSpoilers,enabled=>localStorage.setItem('hideSpoilers',enabled?'on':'off'),{flush:'sync'})

function label(series?:string,season?:number,episode?:number) {
  const seasonText=season==null?'':'S'+String(season).padStart(2,'0')
  const episodeText=episode==null?'E—':'E'+String(episode).padStart(2,'0')
  return [series,seasonText+episodeText].filter(Boolean).join(' · ')
}

export function selectionMask(item:Selection,saved:SavedTitle[]) {
  if (!item.season && item.episode==null) {
    return
  }
  const record=saved.find(entry=>!entry.pinned && entry.id===item.id && entry.key===item.key &&
    (!item.version || entry.version===item.version))
  if (!record?.finished) {
    return label(item.seriesName,item.seasonNumber,item.episode)
  }
}

export function episodeMask(item:Card,record?:SavedTitle,context?:{parent?:Item;season?:number;episode?:number;series?:string}) {
  if (item.folder || item.setName) {
    return
  }
  const match=/^(?:S(\d+)E|#)(\d+)$/i.exec(item.detail)
  const saved=item.saved??record
  if (!match && !saved?.season && saved?.episode==null && !item.feature?.seasonKey &&
    item.feature?.seasonNumber==null && !context?.parent && context?.episode==null) {
    return
  }
  const remote=item.feature?.remote
  const latest=remote && remoteWins(remote,record,item.selectedVersion??record?.version??remote.version??undefined)?remote:record
  if (latest?.finished) {
    return
  }
  const parent=context?.parent
  const season=saved?.seasonNumber??item.feature?.seasonNumber??(match?.[1]?Number(match[1]):context?.season)
  const episode=saved?.episode??context?.episode??(match?Number(match[2]):undefined)
  const name=label(saved?.seriesName || item.feature?.seriesName || context?.series || parent?.name,season,episode)
  const seriesArt=item.artKey && item.artKey!==item.key && item.artKey.startsWith('series:')?item.artKey:undefined
  const tags=seriesArt?saved?.tags:undefined
  const art:Item=parent??{name,key:seriesArt??'masked',folder:false,detail:'',
    feature:tags?{tags,cover:!!tags[0],backdrop:!!tags[1],overview:'',genres:[],rating:null,minutes:null}:undefined}
  return {name,art}
}
