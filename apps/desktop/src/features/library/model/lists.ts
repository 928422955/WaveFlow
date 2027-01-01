import { selectionFor,type Card } from '@/shared/media/domain'

export interface Entry {
  id:string
  item:Card
  version?:string
  series?:string
  season?:number
  episode?:number
  remaining?:number
  latest?:number
  gaps?:number
}
export type Rule=Partial<Record<'text'|'genre'|'country'|'status'|'codec'|'resolution'|'source'|'person',string>> &
  {rating?:number;minutes?:number;year?:number;hdr?:boolean}
export type List={id:string;name:string;items:Entry[];rule?:Rule;cover?:Entry}

export function compactEntry(entry:Entry):Entry{
  const {id,version,series,season,episode}=entry
  const {key,name,detail,folder,artKey,feature}=entry.item
  const item:Card={key,name,detail,folder,artKey}
  if(feature){
    const {tags,cover,backdrop,minutes,seriesName,seasonKey,seasonNumber}=feature
    item.feature={tags,cover,backdrop,minutes,seriesName,seasonKey,seasonNumber,genres:[],overview:'',rating:null}
  }
  return {id,item,version,series,season,episode}
}

function playable(row:Entry){
  const feature=row.item.feature
  const remote=feature?.seasonKey
  const local=row.series && row.episode && row.season!=null?JSON.stringify(['show',row.series.toLocaleLowerCase(),null]):undefined
  const parent=remote??local
  const trail=parent?[{key:parent,name:row.series??'',detail:'',folder:true}]:[]
  const selection=selectionFor(row.item,row.id,trail)
  return {...selection,version:row.version??undefined,episode:row.episode??selection.episode,
    seriesName:selection.seriesName??(row.episode?row.series:undefined),seasonNumber:row.season??selection.seasonNumber}
}

export function entryKey(row:Entry) {
  return JSON.stringify([row.id,row.item.key,row.version??''])
}
export function append(current:Entry[],next:Entry[]) {
  const values=new Map(current.map(entry=>[entryKey(entry),entry]))
  for(const entry of next){
    if (!values.has(entryKey(entry))) {
      values.set(entryKey(entry),entry)
    }
  }
  return [...values.values()]
}
export function prune(entries:Entry[],sources:Set<string>,completed:Set<string>) {
  return entries.filter(row=>sources.has(row.id) && !completed.has(entryKey(row)))
}
export function move(items:Entry[],from:number,to:number) {
  const result=items.slice()
  if(from>=0 && to>=0 && from<items.length && to<items.length){
    result.splice(to,0,...result.splice(from,1))
  }
  return result
}
export function sequence(entries:Entry[],offline:Set<string>,random:boolean) {
  const items=entries.filter(row=>!offline.has(row.id) && !row.item.folder).map(playable)
  if(random){
    for(let index=items.length-1;index>0;index--){
      const other=Math.floor(Math.random()*(index+1))
      ;[items[index],items[other]]=[items[other],items[index]]
    }
  }
  return items
}
