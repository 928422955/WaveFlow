export interface Segment {
  kind:'intro'|'recap'|'outro'
  start:number
  end:number
  community:boolean
}

export interface Chapter {time:number;title:string}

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
