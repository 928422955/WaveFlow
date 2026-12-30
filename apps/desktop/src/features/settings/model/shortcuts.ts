export const defaults={
  mute:'M',fullscreen:'F',miniWindow:'P',trackSettings:'S',picturePanel:'Q',stats:'I',
  'settings.toggleSubs':'V',earlierSub:'Z',laterSub:'X','settings.loop':'L',
  contents:'C',addBookmark:'B'
}
export type Command=keyof typeof defaults
export type Shortcuts=typeof defaults
export const commands=Object.keys(defaults) as Command[]

/** 旧设置占用新增动作默认键时只迁移新键；原有映射损坏则恢复默认值。 */
export function readShortcuts(raw:string|null):Shortcuts {
  const result={...defaults}
  if (!raw) {
    return result
  }
  try {
    const stored=JSON.parse(raw)
    for (const command of commands) {
      const key=stored[command]??defaults[command]
      if (typeof key!=='string' || !/^[A-Z]$/.test(key)) {
        return {...defaults}
      }
      result[command]=key
    }
    for (const command of ['contents','addBookmark'] as const) {
      if (stored[command]===undefined && commands.some(other=>other!==command && result[other]===result[command])) {
        const used=new Set(Object.values(result))
        const available=Array.from('ABCDEFGHIJKLMNOPQRSTUVWXYZ').find(key=>!used.has(key))
        if (available) {
          result[command]=available
        }
      }
    }
    return new Set(Object.values(result)).size===commands.length?result:{...defaults}
  } catch {
    return {...defaults}
  }
}

/** 字母按物理键分派，方向键、翻页键和逐帧键保留原生键码。 */
export function playbackCommand(keys:Shortcuts,code:string) {
  if (!/^Key[A-Z]$/.test(code)) {
    return code
  }
  return commands.find(command=>keys[command]===code.slice(3))
}
