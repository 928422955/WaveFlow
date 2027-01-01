import { defineStore } from 'pinia'
import { ref,shallowRef } from 'vue'
import { append,entryKey,prune,compactEntry,type Entry,type List,type Rule } from '../model/lists'
import type { Card,SavedTitle } from '@/shared/media/domain'

const key='waveflow.lists.v1'
const initial=():List[]=>[{id:'later',name:'',items:[]}]

function read():List[] {
  try {
    const data=JSON.parse(localStorage.getItem(key)??'null')
    if(Array.isArray(data) && data[0]?.id==='later' && data.every(list=>typeof list.name==='string' && Array.isArray(list.items) && list.items.every((entry:Entry)=>entry?.id && entry.item?.key))){
      return data
    }
  } catch {
    return initial()
  }
  return initial()
}
export const useLists=defineStore('personalLists',()=>{
  const lists=shallowRef(read())
  const open=ref(false)
  const prompt=shallowRef<Entry[]>([])
  const error=ref(false)
  const clear=ref(localStorage.getItem('later.clear')==='on')
  function persist(next:List[]){
    try {
      localStorage.setItem(key,JSON.stringify(next))
      lists.value=next
      error.value=false
      return true
    } catch {
      error.value=true
      return false
    }
  }
  function change(id:string,patch:Partial<List>){
    if(patch.cover){patch.cover=compactEntry(patch.cover)}
    return persist(lists.value.map(list=>list.id===id?{...list,...patch}:list))
  }
  function create(name:string,rule?:Rule){
    const id=crypto.randomUUID()
    if(name.trim() && persist([...lists.value,{id,name:name.trim(),items:rule?[]:append([],prompt.value.map(compactEntry)),rule}])){
      prompt.value=[]
      return id
    }
  }
  function add(list:List){
    if(!list.rule && change(list.id,{items:append(list.items,prompt.value.map(compactEntry))})){
      prompt.value=[]
    }
  }
  function offer(item:Card,id:string){
    error.value=false
    prompt.value=[{id,item,version:item.selectedVersion??item.saved?.version}]
    open.value=true
  }
  function reconcile(ids:string[],history:SavedTitle[]){
    const sources=new Set(ids)
    const watched=new Set(history.filter(row=>row.finished && !row.pinned).map(row=>JSON.stringify([row.id,row.key,row.version??''])))
    const next=lists.value.map(list=>{
      const items=prune(list.items,sources,list.id==='later' && clear.value?watched:new Set())
      const cover=list.cover && sources.has(list.cover.id) && (list.rule || items.some(row=>entryKey(row)===entryKey(list.cover!)))?list.cover:undefined
      return items.length===list.items.length && cover===list.cover?list:{...list,items,cover}
    })
    if(next.some((list,index)=>list!==lists.value[index])){
      persist(next)
    }
  }
  function remove(list:List,selection:Entry[]){
    const keys=new Set(selection.map(entryKey))
    return change(list.id,{items:list.items.filter(row=>!keys.has(entryKey(row))),cover:list.cover && keys.has(entryKey(list.cover))?undefined:list.cover})
  }
  return {lists,open,prompt,error,clear,create,change,offer,add,reconcile,remove,persist}
})
