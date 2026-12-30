import { invoke } from '@tauri-apps/api/core'
import { computed, shallowRef } from 'vue'
import { expect, it, vi } from 'vitest'
import { visibleItems, type SavedTitle, type SearchHit, type Source } from '@/shared/media/domain'
import { directoryTitles } from '../model/collections'
import { favoriteFor, fileKey } from '../model/movieGroups'
import { moviePosters, useMovieLibrary } from '../composables/useMovieLibrary'

vi.mock('@tauri-apps/api/core',()=>({invoke:vi.fn()}))

/** 同一万部作品在各库使用相同公开编号和不同来源，模拟跨源进度回退。 */
function films(id:string):SearchHit[] {
  return Array.from({length:10_000},(_,index)=>({
    id,parent:'',series:null,item:{
      key:'video:'+index,name:'Film '+(10_000-index),folder:false,detail:'2025',
      feature:{movieIds:{tmdb:index+1,imdb:null},tags:['',''],overview:'',genres:[],rating:null,minutes:null,cover:false,backdrop:false}
    }
  }))
}

/** 只统计前端派生数据，丢弃预热轮；不把模拟 IPC 当成 WebView 或磁盘耗时。 */
function measure(step:(round:number)=>void) {
  const samples:number[]=[]
  for (let round=0;round<28;round++) {
    const start=performance.now()
    step(round)
    if (round>=3) {
      samples.push(performance.now()-start)
    }
  }
  samples.sort((left,right)=>left-right)
  return {p50:+samples[12].toFixed(2),p95:+samples[23].toFixed(2)}
}

it.runIf(import.meta.env.VITE_BENCH_MOVIE_LIBRARY==='1')('万部作品的进度、推荐变更和切源耗时',async()=>{
  vi.stubGlobal('localStorage',{})
  try {
    for (const count of [1,2,4]) {
      const sources=shallowRef<Source[]>(Array.from({length:count},(_,index)=>({
        id:'library'+index,name:'Library '+index,kind:'emby',endpoint:''
      })))
      const active=shallowRef(sources.value[0])
      const hits=sources.value.flatMap(source=>films(source.id))
      const single=hits.slice(0,10_000).map(hit=>hit.item)
      const history=hits.slice(0,80).map(hit=>({...favoriteFor(hit),pinned:false,duration:120,position:45,updatedAt:10}))
      const saved=shallowRef<SavedTitle[]>(history)
      const library=useMovieLibrary(sources,active,saved,shallowRef(new Set<string>()),shallowRef(new Set<string>()))
      const cards=computed(()=>count===1?visibleItems(single,''):moviePosters(library.works.value,''))
      const bytes=new TextEncoder().encode(JSON.stringify([hits,0,0]))
      vi.mocked(invoke).mockResolvedValueOnce(bytes.buffer)
      await library.load()
      expect(cards.value.length).toBe(10_000)
      expect(library.shelf.value).toHaveLength(80)
      const refresh=measure(round=>{
        saved.value=[{...history[0],position:round%2?45:15,updatedAt:100+round},...history.slice(1)]
        void library.shelf.value
        void cards.value
      })
      const change=count===1?null:measure(round=>{
        saved.value=[{...history[0],id:sources.value[round%count].id},...history.slice(1)]
        void library.shelf.value
        void cards.value
      })
      const switchSource=count===1?null:measure(round=>{
        active.value=sources.value[round%count]
        void library.shelf.value
        void cards.value
      })
      const directories=sources.value.map((source,index)=>{
        const items=hits.slice(index*10_000,(index+1)*10_000).map(hit=>hit.item)
        directoryTitles(items,'','title')
        return {source,items}
      })
      const cachedSwitch=count===1?null:measure(round=>{
        const {source,items}=directories[round%count]
        active.value=source
        void library.shelf.value
        const lookup=library.byFile.value
        for (const item of directoryTitles(items,'','title').slice(0,24)) {
          lookup.get(fileKey(source.id,item.key))
        }
      })
      console.log(JSON.stringify({count,bytes:count===1?0:bytes.byteLength,refresh,change,switchSource,cachedSwitch}))
      vi.mocked(invoke).mockReset()
    }
  } finally {
    vi.unstubAllGlobals()
  }
},60_000)
