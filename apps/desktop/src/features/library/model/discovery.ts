import type { Card } from '@/shared/media/domain'
import { fileKey, groupMovies } from './movieGroups'
import type { MovieLookup, MovieWork } from '../composables/useMovieLibrary'

/** 系列只认元数据中的合集名，不从片名、续集数字或年份猜测。 */
export function filmSetName(item:Card) {
  return item.folder?'':item.feature?.filmSet?.trim()??''
}

/** 发行年缺失时置后，同年按自然片名排序。 */
function releaseOrder(left:Card,right:Card) {
  return (Number(left.detail)||Infinity)-(Number(right.detail)||Infinity) ||
    left.name.localeCompare(right.name,undefined,{numeric:true})
}

/** 同组多版本只算一部电影，封面保留原始来源和文件键。 */
export function filmSets(items:Card[],id:string,works:MovieLookup) {
  const groups=new Map<string,Map<MovieWork|Card,Card>>()
  for (const item of items) {
    const name=filmSetName(item)
    if (!name) {
      continue
    }
    const group=groups.get(name)??new Map<MovieWork|Card,Card>()
    const work=works.get(fileKey(item.sourceId??id,item.key))
    group.set(work??item,item)
    groups.set(name,group)
  }
  const posters:Card[]=[]
  for (const [name,group] of groups) {
    if (group.size<2) {
      continue
    }
    const films=[...group.values()].sort(releaseOrder)
    const cover=films.find(item=>item.feature?.cover)??films[0]
    const backs=films.filter(film=>film!==cover).slice(0,2).reverse()
    posters.push({name,key:'filmSet:'+name,folder:true,parts:group.size,sourceId:cover.sourceId,backs,
      artKey:cover.artKey??cover.key,feature:cover.feature,detail:'',setName:name})
  }
  return posters
}

/** 合集详情允许筛选到只剩一部，不因数量减少而丢失筛选结果。 */
export function setMembers(items:Card[],name:string) {
  return items.filter(item=>filmSetName(item)===name).sort(releaseOrder)
}

/** 优先使用无冲突的作品编号；拆开的不同版本必须能独立移动。 */
export function orderedFilms(items:Card[],name:string,id:string,works:MovieLookup,raw?:string|null) {
  const members=setMembers(items,name)
  const groups=groupMovies(members.map(item=>({id:item.sourceId??id,item,parent:'',series:null})))
  const identities=new Map<string,string>()
  for (const group of groups) {
    for (const hit of group.copies) {
      const file=fileKey(hit.id,hit.item.key)
      const ids=works.get(file)?.identities??group.identities
      identities.set(file,group.copies.length===1 && ids.length?[...ids].sort()[0]:file)
    }
  }
  const rows=members.map(item=>{
    const file=fileKey(item.sourceId??id,item.key)
    return {item,key:identities.get(file)??file}
  })
  if (!raw) {
    return rows
  }
  try {
    const saved:unknown=JSON.parse(raw)
    if (Array.isArray(saved) && saved.every(key=>typeof key==='string')) {
      const rank=new Map(saved.map((key,index)=>[key,index]))
      rows.sort((left,right)=>(rank.get(left.key)??rank.size)-(rank.get(right.key)??rank.size))
    }
  } catch {
    return rows
  }
  return rows
}

/** 仅保存系列内可见的作品键，不改动目录本身。 */
export function moveFilm(rows:{key:string}[],index:number,step:-1|1) {
  if (!rows[index] || !rows[index+step]) {
    return
  }
  const order=rows.map(row=>row.key)
  order.splice(index+step,0,...order.splice(index,1))
  return order
}

/** 同系列优先，其次按重合类型数和评分选择；不以随机影片补空位。 */
export function relatedFilms(selected:Card,items:Card[],id:string,works:MovieLookup) {
  const set=filmSetName(selected)
  const genres=new Set(selected.feature?.genres.filter(Boolean))
  if (selected.folder || selected.saved?.season || !set && !genres.size) {
    return []
  }
  const ownKey=fileKey(selected.sourceId??selected.saved?.id??id,selected.key)
  const ownWork=works.get(ownKey)
  const matches=new Map<MovieWork|Card,{item:Card,same:boolean,score:number}>()
  for (const item of items) {
    if (item.folder) {
      continue
    }
    const same=!!set && filmSetName(item)===set
    const score=item.feature?.genres.filter(genre=>genres.has(genre)).length??0
    if (!same && score===0) {
      continue
    }
    const key=fileKey(item.sourceId??id,item.key)
    const work=works.get(key)
    if (key===ownKey || work && work===ownWork || matches.has(work??item)) {
      continue
    }
    matches.set(work??item,{item,same,score})
  }
  return [...matches.values()].sort((left,right)=>Number(right.same)-Number(left.same) ||
    (left.same?releaseOrder(left.item,right.item):right.score-left.score ||
      (right.item.feature?.rating??0)-(left.item.feature?.rating??0))).slice(0,12).map(match=>match.item)
}

export interface HomeLayout {
  order:string[]
  hidden:string[]
}

/** 单源与统一首页分别保存顺序。忽略旧键、重复键和损坏的设置，新增栏目接在末尾。 */
export function homeLayout(unified:boolean,raw?:string|null):HomeLayout {
  const defaults=['continueWatching',...unified?['movies','shows','filmSets']:['shortcuts','unwatched','filmSets','topRated'],'favorites','recentlyFinished']
  const fallback={order:defaults,hidden:[]}
  if (!raw) {
    return fallback
  }
  try {
    const stored=JSON.parse(raw)
    if (!Array.isArray(stored?.order) || !Array.isArray(stored?.hidden)) {
      return fallback
    }
    const order=[...new Set<string>([...stored.order,...defaults])].filter(name=>defaults.includes(name))
    const hidden=order.filter(name=>stored.hidden.includes(name))
    return hidden.length===order.length?fallback:{order,hidden}
  } catch {
    return fallback
  }
}

/** 只调整首页已有的栏目，不影响侧栏入口和完整分类。 */
export function arrangeHome<Row extends {label:string}>(rows:Row[],layout:HomeLayout) {
  return rows.filter(row=>!layout.hidden.includes(row.label))
    .sort((left,right)=>layout.order.indexOf(left.label)-layout.order.indexOf(right.label))
}
