export { preferenceKey, preferenceScopes, readPreference, type Preference, type Scope } from '@/shared/media/preferences'

/** 自动选轨失败只尝试恢复当前片源的原轨，不写偏好，不因音轨失效阻止播放。 */
export async function restoreAudio(target:number|undefined,original:number|undefined,select:(id:number)=>Promise<void>) {
  if (target===undefined || target===original) {
    return
  }
  try {
    await select(target)
  } catch (error) {
    if (error==='cancelled' || original===undefined) {
      return
    }
    await select(original).catch(()=>{})
  }
}
