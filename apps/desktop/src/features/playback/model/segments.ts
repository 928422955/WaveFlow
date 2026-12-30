export interface Segment {
  kind:'intro'|'recap'|'outro'
  start:number
  end:number
  community:boolean
  inferred?:boolean
}

export interface Chapter {time:number;title:string}

/** 文件替换、时长变化或本地数据损坏时忽略旧标记，保留其他片段来源。 */
export function customIntro(value:string|null,duration:number):Segment|undefined {
  if (!value || !Number.isFinite(duration) || duration<=0) {
    return
  }
  try {
    const saved=JSON.parse(value)
    if (!Number.isFinite(saved?.duration) || Math.abs(saved.duration-duration)>1 ||
      !Number.isFinite(saved.start) || !Number.isFinite(saved.end) ||
      saved.start<0 || saved.end-saved.start<1 || saved.end>=duration) {
      return
    }
    return {kind:'intro',start:saved.start,end:saved.end,community:false}
  } catch {
    return
  }
}

/** 本地修正覆盖同类服务端标记，命名章节只补充缺失的片段类型。 */
export function mergeSegments(custom:Segment|undefined,remote:Segment[],chapters:Chapter[]) {
  const primary=custom?[custom,...remote.filter(entry=>entry.kind!==custom.kind)]:remote
  const named=chapterSegments(chapters)
  const confirmed=primary.filter(segment=>!segment.inferred || !named.some(entry=>entry.kind===segment.kind))
  return [...confirmed,...named.filter(segment=>!confirmed.some(entry=>entry.kind===segment.kind))]
}

/** 仅采用明确命名且能从下一章确定结束点的片段，不靠固定秒数猜测。 */
export function chapterSegments(chapters:Chapter[]):Segment[] {
  const segments:Segment[]=[]
  for (const [index,chapter] of chapters.entries()) {
    const name=chapter.title.trim().toLowerCase()
    const end=chapters[index+1]?.time
    if (!end || end<=chapter.time) {
      continue
    }
    let kind:Segment['kind']
    switch (name) {
      case 'opening': case 'intro': case 'op': case '片头': case '片頭': kind='intro'; break
      case 'recap': case 'previously': case '前情提要': case '前情回顾': case '前情回顧': kind='recap'; break
      case 'outro': case 'ed': case 'credits': case '片尾': kind='outro'; break
      default: continue
    }
    segments.push({kind,start:chapter.time,end,community:false})
  }
  return segments
}

/** 服务端标记覆盖同类章节；越界或接近结束的标记不显示，拒绝跨版本误跳。 */
export function activeSegment(segments:Segment[],position:number,duration:number) {
  return segments.find(segment=>segment.start>=0 && position>=segment.start && position+0.6<segment.end &&
    segment.end<=duration+0.25 && segment.end-segment.start<duration)
}

/** 只在明确片头的前两秒触发；忽略迟到、过长、接近片尾及用户主动定位的片段。 */
export function canSkipIntro(segment:Segment,position:number,duration:number,lastSeek:number) {
  const length=segment.end-segment.start
  return !segment.inferred && segment.kind==='intro' && segment.start>=0 && position>=segment.start && position-segment.start<=2 &&
    lastSeek<segment.start && length>=3 && length<=180 && segment.end<=duration/2
}
