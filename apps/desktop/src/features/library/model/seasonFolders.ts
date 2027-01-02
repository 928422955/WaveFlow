import { episodeOrder, isSpecialSeason, type Item } from '@/shared/media/domain'

export interface SeasonLink {
  folder:Item
  show:Item
  season:number
}

interface Evidence {
  title:string
  key?:string
  season:number
}

const seasonPattern=/^(.*?)(?:第\s*(\d{1,3})\s*季|(?:^|[. _-])(?:season|s)\s*(\d{1,3}))(?=$|[. _-])/i
const episodePattern=/^(.*?)(?:[. _-]*S(\d{1,3})[. _-]*E(\d{1,4})|第\s*(\d{1,3})\s*季\s*第?\s*(\d{1,4})\s*集)(?=$|[. _-])/i

function clean(title:string) {
  return title.normalize('NFKC').replace(/[._\s]+/g,' ').replace(/^[ -]+|[ -]+$/g,'')
}

export function folderHint(name:string) {
  const match=seasonPattern.exec(name.normalize('NFKC').trim())
  const season=Number(match?.[2]??match?.[3])
  if (!match || !season || isSpecialSeason({name,key:'',folder:true,detail:''})) {
    return
  }
  return {season,title:clean(match[1])}
}

function episodeHint(item:Item) {
  const file=episodePattern.exec(item.name.normalize('NFKC'))
  const season=Number(file?.[2]??file?.[4])
  const episode=Number(file?.[3]??file?.[5])
  const index=Number(/^#(\d+)$/.exec(item.detail)?.[1])
  if (file && (!episode || !season || index && index!==episode)) {
    return
  }
  if (!(index || episode) || item.folder || !item.key.startsWith('video:') || isSpecialSeason(item)) {
    return
  }
  return {season,episode:index || episode,title:clean(file?.[1]??'')}
}

export function folderEvidence(folder:Item,items:Item[],parent?:Item):Evidence|undefined {
  const hint=folderHint(folder.name)
  if (!hint || !items.length) {
    return
  }
  const titles=new Map<string,string>()
  const keys=new Set<string>()
  const episodes=new Set<number>()
  for (const item of items) {
    const parsed=episodeHint(item)
    const season=item.feature?.seasonNumber
    if (!parsed || episodes.has(parsed.episode) || parsed.season && parsed.season!==hint.season ||
        season!=null && season!==hint.season) {
      return
    }
    episodes.add(parsed.episode)
    const key=/^season:([^:]+):[^:]+$/.exec(item.feature?.seasonKey??'')
    if (key) {
      keys.add('series:'+key[1])
    }
    for (const title of [hint.title,parsed.title,clean(item.feature?.seriesName??'')]) {
      if (title) {
        titles.set(title.toLowerCase(),title)
      }
    }
  }
  if (!titles.size && !keys.size && parent?.key.startsWith('folder:') && clean(parent.name)) {
    titles.set(clean(parent.name).toLowerCase(),clean(parent.name))
  }
  if (titles.size>1 || keys.size>1 || !titles.size && !keys.size) {
    return
  }
  return {season:hint.season,title:[...titles.values()][0]??'',key:[...keys][0]}
}

export function identifyShow(evidence:Evidence,items:Item[]) {
  const candidates=items.filter(item=>item.key.startsWith('series:') &&
    (!evidence.key || evidence.key===item.key) &&
    (!evidence.title || clean(item.name).toLowerCase()===evidence.title.toLowerCase()))
  return candidates.length===1?candidates[0]:undefined
}

export function seasonChoices(seasons:Item[],links:SeasonLink[],series:Item) {
  const extra=links.filter(link=>link.show.key===series.key).map(({folder,season})=>({
    ...folder,detail:'#'+String(season).padStart(2,'0'),matchedSeason:season
  }))
  return extra.length?[...seasons,...extra].sort((left,right)=>
    Number(left.detail.replace(/^#/,''))-Number(right.detail.replace(/^#/,''))):seasons
}

export function matchedEpisodes(items:Item[]) {
  return episodeOrder(items.map(item=>{
    const match=episodeHint(item)
    return match?{...item,detail:'#'+String(match.episode).padStart(2,'0')}:item
  }))
}

export function seasonEntry(trail:Item[]) {
  const last=trail.at(-1)
  return last?.matchedSeason || last?.key.startsWith('season:')?last:undefined
}
