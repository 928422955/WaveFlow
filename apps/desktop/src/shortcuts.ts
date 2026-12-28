export const defaults={
  mute:'M',fullscreen:'F',miniWindow:'P',trackSettings:'S',picturePanel:'Q',stats:'I',
  'settings.toggleSubs':'V',earlierSub:'Z',laterSub:'X','settings.loop':'L'
}
export type Command=keyof typeof defaults
export type Shortcuts=typeof defaults
export const commands=Object.keys(defaults) as Command[]

/** 仅接受已知动作的单字母键；冲突或损坏时恢复整套默认值，避免动作丢失。 */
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
