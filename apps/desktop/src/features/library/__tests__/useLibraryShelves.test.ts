import { ref, shallowReactive } from 'vue'
import { expect, it } from 'vitest'
import { homeLayout } from '../model/discovery'
import type { Card, SavedTitle } from '@/shared/media/domain'
import { useLibraryShelves } from '../composables/useLibraryShelves'

/** 用字段访问次数而非机器耗时判断是否重复遍历一万条记录。 */
function library() {
  let visits=0
  const items=Array.from({length:10000},(_,index):Card=>({
    name:String(index),key:'video:'+index,folder:false,detail:'',
    get feature() {
      visits++
      return undefined
    }
  }))
  const props=shallowReactive({
    items,source:{id:'local',kind:'local' as const,name:'local',endpoint:''},
    expanded:'',search:'',layout:homeLayout(false),filmCards:[],trail:[],works:new Map()
  })
  const progress=ref(new Map<string,SavedTitle>())
  const personal=ref<{recent:Card[];favorites:Card[];finished:Card[]}>({recent:[],favorites:[],finished:[]})
  const shelves=useLibraryShelves(props,ref(true),progress,personal,()=>undefined)
  return {props,progress,personal,shelves,visits:()=>visits}
}

it('万条目录隐藏评分和合集时不读元数据，布局和断点变化不重扫已展示的栏目',()=>{
  const {props,progress,personal,shelves,visits}=library()
  props.layout={...props.layout,hidden:['filmSets','topRated']}
  expect(shelves.value.map(row=>row.label)).toEqual(['shortcuts','unwatched'])
  expect(visits()).toBe(0)
  props.layout=homeLayout(false)
  const unseen=shelves.value.find(row=>row.label==='unwatched')!.entries
  expect(unseen).toHaveLength(10000)
  expect(visits()).toBe(20000)
  const record={id:'local',key:'video:1',name:'1',pinned:false,duration:90,position:23}
  progress.value=new Map([[record.key,record]])
  personal.value.recent=[props.items[1]]
  expect(shelves.value[0].label).toBe('continueWatching')
  expect(shelves.value.find(row=>row.label==='unwatched')!.entries).toBe(unseen)
  progress.value=new Map([[record.key,{...record,finished:true}]])
  expect(shelves.value.find(row=>row.label==='unwatched')!.entries).toHaveLength(9999)
  expect(visits()).toBe(20000)
  props.items=props.items.slice(0,20)
  expect(shelves.value.find(row=>row.label==='unwatched')!.entries).toHaveLength(19)
  expect(visits()).toBe(20040)
})

it('统一片库展开时忽略首页隐藏项，剧集与普通文件夹分开',()=>{
  const {props,shelves,visits}=library()
  props.items=[props.items[0],{key:'series:a',folder:true,name:'A',detail:''},{key:'folder:b',folder:true,name:'B',detail:''}]
  props.layout={...homeLayout(true),hidden:['movies','filmSets']}
  props.expanded='unified'
  expect(shelves.value.map(row=>[row.label,row.entries.length])).toEqual([['shows',1]])
  props.expanded='unifiedMovies'
  expect(shelves.value[0].entries[0].key).toBe('video:0')
  props.expanded='unified'
  props.search='A'
  expect(shelves.value.map(row=>row.label)).toEqual(['shows','movies'])
  expect(visits()).toBe(0)
})
