export const fontLanguages=['default','zh','en','ja','ko'] as const
const aliases:Record<string,string>={chi:'zh',zho:'zh',cmn:'zh',eng:'en',jpn:'ja',kor:'ko'}

export function readCaptionStyle(raw:string|null) {
  let saved
  try {
    saved=JSON.parse(raw??'null')
  } catch {
    saved=null
  }
  const color=(key:string,fallback='#000000')=>typeof saved?.[key]==='string' && /^#[a-f0-9]{6}$/i.test(saved[key])?String(saved[key]):fallback
  const fonts:Record<string,string>={}
  for (const language of fontLanguages) {
    const name=saved?.fonts?.[language]
    fonts[language]=typeof name==='string' && /^[\p{L}\p{M}\p{N} ._-]{1,40}$/u.test(name)?name:''
  }
  const range=(key:string,max:number,fallback=0)=>{
    const value=saved?.[key]
    return Number.isFinite(value) && value>=0 && value<=max?Number(value):fallback
  }
  return {fonts,bold:saved?.bold===true,force:saved?.force===true,color:color('color','#ffffff'),
    outline:range('outline',6,1.65),border:color('border'),shadow:color('shadow'),offset:Math.round(range('offset',8)),
    background:color('background'),opacity:Math.round(range('opacity',100))}
}

export function captionStyle(raw:string|null,language:string) {
  const {fonts,opacity,background,...style}=readCaptionStyle(raw)
  const code=language.toLowerCase().split(/[-_]/)[0]
  const alpha=Math.round(opacity*255/100).toString(16).padStart(2,'0')
  const key=aliases[code]??code
  const font=Object.hasOwn(fonts,key) && fonts[key] || fonts.default
  return {...style,font,background:'#'+alpha+background.slice(1)}
}
