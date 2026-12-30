import { inject, provide, type EmitFn, type InjectionKey } from 'vue'
import type { CinemaProps, CinemaEvents } from '../model/cinema'
import { useCinemaModel } from './useCinemaModel'
import { useCinemaViewport } from './useCinemaViewport'
import { useCinemaActions } from './useCinemaActions'

const cinemaKey:InjectionKey<ReturnType<typeof provideCinema>>=Symbol('cinema')

/** 片库和详情共享当前视口，不在路由切换时重复加载目录。 */
export function provideCinema(props:CinemaProps,emit:EmitFn<CinemaEvents>) {
  const model=useCinemaModel(props,emit)
  const ui={...model,...useCinemaViewport(model),...useCinemaActions(model)}
  provide(cinemaKey,ui)
  return ui
}

/** 仅允许片库组件访问本页的浏览会话。 */
export function useCinema() {
  const ui=inject(cinemaKey)
  if (!ui) {
    throw new Error('Missing library session')
  }
  return ui
}
