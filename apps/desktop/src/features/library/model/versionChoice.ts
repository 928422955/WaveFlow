import { matchesLanguage } from '@/shared/media/tracks'
import type { Version } from '@/shared/media/domain'

type Choice={version?:Version;offline:boolean;audio:string;subtitle:string}
type Reason='tracks'|'audio'|'subtitles'|'screen'

export function offerCopies(id:string,copies:readonly {id:string}[]|undefined,offline:Set<string>) {
  return offline.has(id) && !!copies?.some(copy=>!offline.has(copy.id))
}

export function detailVersion(versions:Version[],selected?:string,progress?:string) {
  return selected??progress??versions.find(entry=>entry.active)?.id??versions[0]?.id
}

function matches(labels:string[]|undefined,language:string) {
  return labels?.some(title=>{
    if (/commentary|评论|評論|口述|forced|强制|強制/i.test(title) ||
      (language==='zh' && /繁体|繁體|\bcht\b/i.test(title)) ||
      (language==='zh-Hant' && /简体|簡體|\bchs\b/i.test(title))) {
      return false
    }
    return matchesLanguage({title,lang:title.split(/[\s/·]+/)[0],forced:false},language)
  })
}

export function recommendVersion(rows:Choice[],display:{width:number;height:number}) {
  let best:{index:number;reason:Reason;score:number}|undefined
  for (const [index,{version,offline,audio,subtitle}] of rows.entries()) {
    if (offline || !version) {
      continue
    }
    const sound=matches(version.info?.audio,audio)
    const captions=matches(version.info?.subtitles,subtitle)
    const scale=version.width && version.height && display.width && display.height?
      Math.max(version.width/display.width,version.height/display.height):0
    if (!sound && !captions && !scale) {
      continue
    }
    const fit=scale?Math.min(scale,1/scale):0
    const score=(sound?2:0)+(captions?2:0)+fit
    const reason=sound && captions?'tracks':sound?'audio':captions?'subtitles':'screen'
    if (!best || score>best.score) {
      best={index,score,reason}
    }
  }
  return best
}
