import { inject, provide, type InjectionKey } from 'vue'
import { createDesktop } from './createDesktop'

type Desktop=ReturnType<typeof createDesktop>
const desktopKey:InjectionKey<Desktop>=Symbol('desktop')

/** 每个根实例拥有独立会话，页面路由切换不重复注册全局监听。 */
export function provideDesktop() {
  const desktop=createDesktop()
  provide(desktopKey,desktop)
  return desktop.shell
}

/** 保持原始 ref 身份，避免把整个片库包装成深响应式状态。 */
export function useDesktopPart<Key extends keyof Desktop>(key:Key):Desktop[Key] {
  const desktop=inject(desktopKey)
  if (!desktop) {
    throw new Error('Missing desktop session')
  }
  return desktop[key]
}
