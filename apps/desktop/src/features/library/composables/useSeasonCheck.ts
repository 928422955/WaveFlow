import { ref } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import { isMediaServer, type Item, type Source } from '@/shared/media/domain'
import type { useEpisodeUpdates } from './useEpisodeUpdates'

interface SeasonReport {
  total:number
  checked:number
  added:number
  failed:number
  busy:boolean
}

/** 一次只检查当前来源，网络中断时停止整批，单个目录异常不阻塞其他季。 */
export function useSeasonCheck(updates:ReturnType<typeof useEpisodeUpdates>,
  publish:(id:string,key:string,items:Item[])=>void,connectionIssue:(source:Source,error:unknown)=>unknown) {
  const report=ref<SeasonReport>()
  let revision=0
  let running:number|undefined
  let timer:number|undefined
  let retry:{id:string,until:number,keys:Set<string>}|undefined

  /** 本地先失效，原生端按代次终止仍在等待的网络请求。 */
  function stop() {
    revision++
    window.clearTimeout(timer)
    report.value=undefined
    if (running!==undefined) {
      void invoke('season_batch',{cancel:running}).catch(()=>{})
      running=undefined
    }
  }

  /** 两个工作协程逐季发布；后台失败只安排重试，不替换前台连接状态。 */
  async function check(source:Source,silent=false) {
    if (report.value?.busy || !isMediaServer(source.kind)) {
      return
    }
    const all=updates.targets(source.id)
    const pending=silent && retry?.id===source.id && retry.until>Date.now()?retry.keys:undefined
    const failed=new Set<string>()
    const retrying=pending?all.filter(item=>pending.has(item.key)):[]
    const targets=retrying.length?retrying:all
    if (!targets.length) {
      return
    }
    stop()
    retry=undefined
    const current=revision
    const progress={total:targets.length,checked:0,added:0,failed:0,busy:true}
    if (!silent) {
      report.value=progress
    }
    const status=report.value??progress
    let cursor=0

    /** 每次请求前后核对检查代次，取消后不写入过期目录。 */
    async function worker(batch:number) {
      while (current===revision && cursor<targets.length) {
        const target=targets[cursor++]
        try {
          const entries=await invoke<Item[]>('browse',{id:source.id,key:target.key,batch})
          if (current!==revision) {
            return
          }
          const added=updates.visit(source.id,target,entries)
          if (added===undefined) {
            failed.add(target.key)
            status.failed++
          } else {
            status.added+=added
            publish(source.id,target.key,entries)
          }
        } catch (error) {
          if (current!==revision) {
            return
          }
          const unavailable=silent?['network','server','auth','credentials'].includes(String(error)):connectionIssue(source,error)
          if (error==='cancelled' || unavailable) {
            stop()
            return
          }
          failed.add(target.key)
          status.failed++
        }
        status.checked++
      }
    }

    try {
      const batch=await invoke<number>('season_batch')
      if (current!==revision) {
        return
      }
      running=batch
      await Promise.all([worker(batch),worker(batch)])
    } catch {
      status.failed=targets.length
    }
    if (current===revision) {
      running=undefined
      status.busy=false
      if (silent && !retrying.length && failed.size && failed.size<targets.length) {
        retry={id:source.id,until:Date.now()+3600000,keys:failed}
      }
      if (!silent) {
        timer=window.setTimeout(stop,6000)
      }
      return status.failed===0
    }
  }

  return {report,check,stop}
}
