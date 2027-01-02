export type QualityStatus='idle'|'loading'|'ready'|'unavailable'|'denied'|'incompatible'|'switching'|'rejected'

/** 原画和控制栏共用分辨率规则，宽银幕裁边的 4K 仍按长边识别。 */
export function resolutionLabel(source?:{width?:number|null;height?:number|null}) {
  const {width,height}=source??{}
  if (!height || !width) {
    return ''
  }
  const pixels=Math.max(width,height)
  if (pixels>=7680) {
    return '8K'
  }
  if (pixels>=3840) {
    return '4K'
  }
  return Math.min(width,height)+'p'
}

export interface Quality {
  resolution:string
  bitrate:number
}

/** 只统一菜单文字，发给服务器的分辨率字段仍使用原值。 */
export function qualityName(entry:Quality) {
  const edge=shortEdge(entry.resolution)
  switch (edge) {
    case 4320: return '8K'
    case 2160: return '4K'
    default: return edge?edge+'p':entry.resolution
  }
}

/** 精确档位必须同时匹配服务端分辨率标识与码率。 */
export function profileId(entry:Quality) {
  return entry.resolution+':'+entry.bitrate
}

/** 按短边分辨率聚合码率档位，兼容“720”和“720p”等不同写法，组内按码率降序。 */
export function qualityGroups(choices:Quality[]) {
  const groups=new Map<number,{edge:number,resolution:string,label:string,entries:Quality[]}>()
  for (const entry of choices) {
    const edge=shortEdge(entry.resolution)
    const existing=groups.get(edge)
    if (existing) {
      if (!existing.entries.some(choice=>choice.bitrate===entry.bitrate)) {
        existing.entries.push(entry)
      }
      continue
    }
    groups.set(edge,{edge,resolution:entry.resolution,label:qualityName(entry),entries:[entry]})
  }
  return [...groups.values()]
    .map(group=>({...group,entries:[...group.entries].sort((left,right)=>right.bitrate-left.bitrate)}))
    .sort((left,right)=>right.edge-left.edge)
}

/** 菜单优先显示短码率，同分辨率舍入后重名时改用精确的 kbps 区分。 */
export function qualityRate(entry:Quality,options:Quality[]=[]) {
  const hundredths=Math.round(entry.bitrate/10_000)
  if (entry.bitrate<1_000_000 || options.some(other=>shortEdge(other.resolution)===shortEdge(entry.resolution) &&
      other.bitrate!==entry.bitrate && Math.round(other.bitrate/10_000)===hundredths)) {
    return entry.bitrate/1000+' kbps'
  }
  return hundredths/100+' Mbps'
}

/** 只解释服务端提供的短边标识，不从文件标题推断档位。 */
function shortEdge(label:string) {
  switch (label.toLowerCase()) {
    case '4k': return 2160
    case '8k': return 4320
    default: return Number(label.replace(/p$/i,''))
  }
}
