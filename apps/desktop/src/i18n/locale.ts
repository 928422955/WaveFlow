import zhCN from './zh-CN'
import zhTW from './zh-TW'
import en from './en'

export const messages={'zh-CN':zhCN,'zh-TW':zhTW,en} as const

/** 尊重手动选择；未设置时按系统脚本或地区区分简繁，其他语言回退英文。 */
export function interfaceLocale(language:string) {
  if (/^zh-(Hant|TW|HK|MO)(-|$)/i.test(language)) {
    return 'zh-TW'
  }
  return /^zh(-|$)/i.test(language)?'zh-CN':'en'
}
