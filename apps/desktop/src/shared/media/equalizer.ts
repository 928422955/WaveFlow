export const frequencies=['31','63','125','250','500','1k','2k','4k','8k','16k']
export const presets={
  flat:[0,0,0,0,0,0,0,0,0,0],
  cinema:[3,2,1,-1,0,1,2,2,1,0],
  clarity:[-2,-2,-1,0,1,2,3,2,1,0]
}

export function equalizerBands(raw:string|null):number[] {
  try {
    const bands=JSON.parse(raw??'null')
    if (Array.isArray(bands) && bands.length===10 && bands.every(gain=>Number.isInteger(gain) && Math.abs(gain)<=12)) {
      return bands
    }
  } catch {
    return [...presets.flat]
  }
  return [...presets.flat]
}
