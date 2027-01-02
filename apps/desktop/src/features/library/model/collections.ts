import { visibleItems, type Item } from '@/shared/media/domain'

export const sortModes=['title','year','rating'] as const
export type SortMode=typeof sortModes[number]

const orderedDirectories=new WeakMap<Item[],{mode:SortMode,titles:Item[]}>()
const directoryOrder=new Intl.Collator('zh-CN',{numeric:true,sensitivity:'base'})

/** 只缓存不可变目录最近一次完整排序，刷新换数组后自动失效，不保留搜索词。 */
export function directoryTitles(items:Item[],search:string,mode:SortMode) {
  const cached=orderedDirectories.get(items)
  const term=search.trim().toLocaleLowerCase()
  if (cached?.mode===mode) {
    return term?cached.titles.filter(item=>item.name.toLocaleLowerCase().includes(term)):cached.titles
  }
  const titles=sortTitles(visibleItems(items,term,directoryOrder),mode)
  if (!term) {
    orderedDirectories.set(items,{mode,titles})
  }
  return titles
}

/** 将真实剧集与目录区分开，文件夹不在影片分类里重复出现。 */
export function isSeries(item:Item) {
  return item.key.startsWith('series:') || item.key.startsWith('["show"')
}

function isMediaTitle(item:Item) {
  return !item.folder || isSeries(item) || item.key.startsWith('["movie"')
}

/** 输入已经按标题自然排序；同年、同分沿用标题顺序，不改变来源缓存。 */
export function sortTitles(items:Item[],mode:SortMode) {
  switch (mode) {
    case 'year':
      return [...items].sort((left,right)=>(Number(right.detail)||0)-(Number(left.detail)||0))
    case 'rating':
      return [...items].sort((left,right)=>(right.feature?.rating??0)-(left.feature?.rating??0))
    default:
      return items
  }
}

/** 每种类型选取一幅真实剧照；没有剧照时由界面只显示渐变与类型名。 */
export function genreRepresentatives(items:Item[]) {
  const covers=new Map<string,Item>()
  for (const item of items) {
    if (!isMediaTitle(item)) {
      continue
    }
    for (const name of item.feature?.genres??[]) {
      if (!name.trim()) {
        continue
      }
      if (!covers.has(name) || (!covers.get(name)?.feature?.backdrop && item.feature?.backdrop)) {
        covers.set(name,item)
      }
    }
  }
  return [...covers].sort(([left],[right])=>left.localeCompare(right))
}

/** 只筛选片库里的电影和剧，不以已看完某集推断全剧完播。 */
export function collection(items:Item[],section:string,finished?:ReadonlySet<string>) {
  switch (section) {
    case 'folders':
      return items.filter(item=>item.folder && item.key.startsWith('folder:'))
    case 'catalog':
      return items.filter(isMediaTitle)
    case 'movies':
      return items.filter(item=>!item.folder)
    case 'shows':
      return items.filter(isSeries)
    case 'unwatched':
      return items.filter(item=>isMediaTitle(item) && !finished?.has(item.key))
    case 'topRated':
      return sortTitles(items.filter(item=>!item.folder && (item.feature?.rating??0)>0),'rating')
    default:
      if (section.startsWith('genre:')) {
        return items.filter(item=>isMediaTitle(item) && item.feature?.genres.includes(section.slice(6)))
      }
      return items
  }
}
