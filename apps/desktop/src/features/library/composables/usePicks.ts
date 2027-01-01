import {computed,ref,shallowRef,watch} from 'vue'
import {invoke} from '@tauri-apps/api/core'
import {useDesktopPart} from '@/desktop/context'
import {saveFavorites} from '@/shared/media/history'
import {append,entryKey,move,sequence,type Entry,type Rule} from '../model/lists'
import {useLists} from '../stores/listStore'

export function usePicks(){
  const library=useDesktopPart('library')
  const store=useLists()
  const tab=ref('filter')
  const rule=ref<Rule>({})
  const results=shallowRef<Entry[]>([])
  const selection=shallowRef<Entry[]>([])
  const selecting=ref(false)
  const name=ref('')
  const confirm=ref(false)
  const loading=ref(false)
  const more=ref(false)
  const list=computed(()=>store.lists.find(item=>item.id===tab.value))
  const manual=computed(()=>list.value && !list.value.rule?list.value:undefined)
  const rows=computed(()=>manual.value?.items??results.value)
  const chosen=computed(()=>new Set(selection.value.map(entryKey)))
  const tonight=ref(0)
  const offset=ref(0)
  const selectedTab=computed(()=>['filter','tonight'].includes(tab.value))
  const correcting=ref(false)
  let request=0

  function close(){
    request++
    store.open=false
    store.prompt=[]
    selection.value=[]
    selecting.value=false
    correcting.value=false
    confirm.value=false
  }
  function reconcile(){
    store.reconcile(library.sources.value.map(source=>source.id),library.shelf.value)
  }
  function choose(id:string){
    if(tab.value!==id){results.value=[];more.value=false}
    tab.value=id
    selection.value=[]
    selecting.value=false
    confirm.value=false
    correcting.value=false
    tonight.value=0
    name.value=''
  }
  function nextPick(){
    if(tonight.value+1>=results.value.length){
      void load()
      tonight.value=0
    } else {
      tonight.value++
    }
  }
  function read(filter:Rule & {series?:boolean;tonight?:boolean;queue?:boolean},offset:number){
    const overlay=library.shelf.value.filter(title=>title.remoteOnly && !title.pinned).map(({id,key,position,finished,version,updatedAt})=>
      ({id,key,position,finished:!!finished,version,updatedAt}))
    return invoke<Entry[]>('library_picks',{filter,offset,overlay})
  }
  async function load(extend=false){
    const revision=++request
    if(!extend){
      results.value=[]
      offset.value=0
      tonight.value=0
    }
    if(!store.open || manual.value || store.prompt.length){
      loading.value=false
      return
    }
    loading.value=true
    store.error=false
    try {
      const filter=tab.value==='following'?{series:true}:list.value?.rule??{...rule.value,tonight:tab.value==='tonight'}
      const page=await read(filter,offset.value)
      if(revision===request){
        more.value=page.length>60
        offset.value+=60
        results.value=append(results.value,page.slice(0,60))
      }
    } catch {
      if(revision===request){store.error=true}
    } finally {
      if(revision===request){loading.value=false}
    }
  }
  watch([tab,rule,()=>store.open,()=>!!store.prompt.length],(_,__,cleanup)=>{
    request++
    if(!store.open){return}
    if(!library.starting.value && library.sources.value.length){reconcile()}
    if(!manual.value){loading.value=true}
    const timer=window.setTimeout(()=>void load(),150)
    cleanup(()=>window.clearTimeout(timer))
  },{deep:true,immediate:true})
  watch(rule,()=>{
    selection.value=[]
    correcting.value=false
  },{deep:true})
  async function playAll(shuffle=false){
    if(!list.value || loading.value){return}
    if(!list.value.rule || !more.value){play(rows.value,shuffle);return}
    const revision=++request
    loading.value=true
    try {
      const all=await read({...list.value.rule,queue:true},0)
      if(request===revision && store.open){play(all,shuffle)}
    }catch{if(request===revision){store.error=true}}
    finally{if(request===revision){loading.value=false}}
  }
  function play(entries:Entry[],shuffle=false){
    const queue=sequence(entries,library.movies.unavailable.value,shuffle)
    if(!queue.length){store.error=true;return}
    close()
    library.playList(queue)
  }
  function click(row:Entry){
    if(selecting.value){
      selection.value=chosen.value.has(entryKey(row))?selection.value.filter(item=>entryKey(item)!==entryKey(row)):[...selection.value,row]
    } else {
      play([row])
    }
  }
  function reorder(from:number,to:number){
    if(manual.value){store.change(manual.value.id,{items:move(manual.value.items,from,to)})}
  }
  function create(smart:boolean){
    const id=store.create(name.value,smart?{...rule.value}:undefined)
    if(id){choose(id)}
  }
  async function bulk(action:'done'|'unpin'|'remove'){
    const selected=selection.value
    if(!selected.length || loading.value){return}
    loading.value=true
    try {
      if(action==='remove' && manual.value){
        if(!store.remove(manual.value,selected)){return}
      } else {
        const titles=selected.map(row=>({id:row.id,key:row.item.key,name:row.item.name,version:row.version??undefined,artKey:row.item.artKey,
          position:0,duration:row.item.feature?.remote?.duration??(row.item.feature?.minutes??0)*60,finished:true,pinned:action==='unpin'}))
        if(action==='unpin'){
          await saveFavorites(titles,true)
        } else {
          await invoke('mark_watched',{titles})
        }
        await library.refreshShelf()
        reconcile()
      }
      selection.value=[]
      selecting.value=false
      await load()
    } catch {store.error=true} finally {loading.value=false}
  }
  return {store,library,tab,rule,results,rows,manual,list,selectedTab,selection,selecting,chosen,name,confirm,loading,more,tonight,correcting,
    close,choose,play,playAll,click,reorder,create,load,nextPick,bulk,reconcile}
}
