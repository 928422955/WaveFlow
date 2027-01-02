import { subtitleFormat, type Selection } from '@/shared/media/domain'
import { aggregateSubtitles, combinedEpisodes, durationBand, episodeTags, subtitleGroup, type SubtitleHit, type SubtitleProfile, type SubtitleRank } from './subtitleSearch'

const storageKey='seasonSubtitlePreferences'
type StoragePort=Pick<Storage,'getItem'|'setItem'>
type Preference={key:string;group:string;languages:string;format:string}

function scope(item:Selection) {
  if (!item.id || !item.season || !item.seasonNumber || item.seasonNumber<1 ||
    !item.episode || item.episode<1 || item.autoplayBlocked || item.season.startsWith('season:.local:')) {
    return
  }
  return JSON.stringify([item.id,item.season,item.seasonNumber])
}

function read(storage:StoragePort):Preference[] {
  try {
    const saved:unknown=JSON.parse(storage.getItem(storageKey)??'[]')
    return Array.isArray(saved)?saved.filter(row=>row && typeof row.key==='string' && typeof row.group==='string' &&
      typeof row.languages==='string' && typeof row.format==='string').slice(-100):[]
  } catch {
    return []
  }
}

function preference(item:Selection,hit:SubtitleHit & {codes:string[];fit:number},seconds:number) {
  const name=hit.name.normalize('NFKC')
  const tags=episodeTags(name)
  const group=subtitleGroup((name+' '+hit.release).replace(/^\[zmk\.pw\]\s*/i,''))
  if (!group || hit.fit<0 || hit.vote===-1 || !hit.codes.length || durationBand(hit,seconds)===2 ||
    tags.length!==1 || combinedEpisodes(name) || combinedEpisodes(hit.release) ||
    [...tags,...episodeTags(hit.release)].some(([season,episode])=>season!==item.seasonNumber || episode!==item.episode)) {
    return
  }
  return {group,languages:[...hit.codes].sort().join(','),format:subtitleFormat(name)}
}

export function learnChoice(storage:StoragePort,item:Selection,hit:SubtitleHit,seconds=0,profile?:SubtitleProfile) {
  const key=scope(item)
  if (!key) {
    return
  }
  const [candidate]=aggregateSubtitles([hit],seconds,undefined,profile)
  const value=preference(item,candidate,seconds)
  if (!value) {
    return
  }
  const rows=read(storage).filter(entry=>entry.key!==key).slice(-99)
  storage.setItem(storageKey,JSON.stringify([...rows,{key,...value}]))
}

export function seasonRank(storage:StoragePort,item:Selection,seconds:number):SubtitleRank|undefined {
  const key=scope(item)
  const saved=key && read(storage).find(row=>row.key===key)
  if (!saved) {
    return
  }
  return hit=>{
    const value=preference(item,hit,seconds)
    if (!value || value.group!==saved.group || value.languages!==saved.languages) {
      return 0
    }
    return value.format===saved.format?2:1
  }
}
