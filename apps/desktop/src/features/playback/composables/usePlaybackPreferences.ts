import { computed, ref, type Ref } from 'vue'
import { useI18n } from 'vue-i18n'
import type { audioProfile, Selection } from '@/shared/media/domain'
import { searchLanguage } from '@/features/subtitles/model/subtitleSearch'
import { preferenceKey, preferenceScopes, readPreference, type Preference, type Scope } from '../model/preferences'

const scopeNames={global:'scopeGlobal',source:'scopeSource',series:'scopeSeries',file:'scopeFile'}
const speeds=[0.5,0.75,1,1.25,1.5,1.75,2].map(rate=>({value:String(rate),label:rate+'×'}))

/** 按当前片源、剧集与版本读取偏好，编辑范围与实际生效的范围相互独立。 */
export function usePlaybackPreferences(
  props:{item:Selection},
  version:Ref<string|undefined>,
  currentAudioProfile:Ref<ReturnType<typeof audioProfile>>,
  applySpeed:(rate:number)=>void
) {
  const {t,locale}=useI18n()
  const scopes=computed(()=>preferenceScopes(props.item,version.value))
  const editScope=ref<Scope>('global')
  const scopeOptions=computed(()=>[...scopes.value.keys()].map(value=>({value,label:t(scopeNames[value])})))
  const preferenceRevision=ref(0)
  const preferredAudio=computed(()=>effective('preferredAudio'))
  const preferredSub=computed(()=>effective('preferredSub'))
  const languages=computed(()=>Object.entries({en:'english',ja:'japanese',ko:'korean'}).map(([value,key])=>({value,label:t(key)})))
  const profileKey=computed(()=>scopes.value.has('series')?preferenceKey(scopes.value,'series','audioProfile'):undefined)
  const audioOptions=computed(()=>{
    const options=[{value:'original',label:t('original')},{value:'zh',label:t('chinese')},...languages.value]
    if (editScope.value==='series' && (currentAudioProfile.value || configured('preferredAudio')==='follow')) {
      options.unshift({value:'follow',label:t('followAudio')})
    }
    return options
  })
  const subOptions=computed(()=>[{value:'zh',label:'简体中文'},{value:'zh-Hant',label:'繁體中文'},...languages.value,{value:'off',label:t('off')}])
  const preferenceRows=computed(()=>([
    {field:'preferredAudio',label:t('preferredAudio'),choices:audioOptions.value,test:'preferred-audio'},
    {field:'preferredSub',label:t('preferredSub'),choices:subOptions.value,test:'preferred-sub'},
    {field:'speed',label:t('defaultSpeed'),choices:speeds,test:'preferred-speed'}
  ] as const).map(row=>({
    ...row,
    value:configured(row.field),
    choices:editScope.value==='global'?row.choices:[{value:'inherit',label:t('inheritSetting')},...row.choices]
  })))

  /** 新文件优先编辑剧集级偏好；独立影片默认编辑全局设置。 */
  function resetScope() {
    editScope.value=scopes.value.has('series')?'series':'global'
  }

  /** 明确指定文件音轨时不沿用切换版本前的轨道。 */
  function hasFileAudio() {
    return !!localStorage.getItem(preferenceKey(scopes.value,'file','preferredAudio'))
  }

  /** 每次加载都重新读取倍速，包含其他页面写入的偏好。 */
  function preferredSpeed() {
    return effective('speed')
  }

  /** 读取当前文件的有效语言或倍速；从旧版全局偏好平滑迁移。 */
  function effective(field:Preference) {
    void preferenceRevision.value
    const saved=readPreference(localStorage,scopes.value,field)
    if (saved) {
      return saved
    }
    switch (field) {
      case 'preferredAudio': return 'original'
      case 'preferredSub': return searchLanguage(null,locale.value)
      case 'speed': return '1'
    }
  }

  /** 设置页显示当前层的值，不把来自其他层的偏好复制到当前层。 */
  function configured(field:Preference) {
    void preferenceRevision.value
    const scope=editScope.value
    if (!scopes.value.has(scope)) {
      return 'inherit'
    }
    const value=localStorage.getItem(preferenceKey(scopes.value,scope,field))
    if (value || scope!=='global') {
      return value??'inherit'
    }
    return field==='preferredSub'?searchLanguage(null,locale.value):field==='speed'?'1':'original'
  }

  /** 清除覆盖时恢复上级配置；设置默认语言不打断手动选择的当前轨道。 */
  function configure(field:Preference,value:string,scope=editScope.value) {
    const key=preferenceKey(scopes.value,scope,field)
    if (field==='preferredAudio' && scope==='series' && profileKey.value) {
      if (value!=='follow') {
        localStorage.removeItem(profileKey.value)
      }
      if (value==='follow' && currentAudioProfile.value) {
        localStorage.setItem(profileKey.value,JSON.stringify(currentAudioProfile.value))
      }
    }
    if (value==='inherit') {
      localStorage.removeItem(key)
    } else {
      localStorage.setItem(key,value)
    }
    preferenceRevision.value++
    if (field==='speed') {
      applySpeed(Number(preferredSpeed()))
    }
  }

  /** 快速倍速菜单默认只影响本剧，有单文件设置时优先修改该文件。 */
  function changeSpeed(rate:number) {
    const stored=[...scopes.value.keys()].reverse().find(scope=>localStorage.getItem(preferenceKey(scopes.value,scope,'speed'))!==null)
    const scope=stored==='file'?'file':scopes.value.has('series')?'series':stored??'global'
    configure('speed',String(rate),scope)
  }

  return {
    editScope,scopeOptions,preferenceRows,configure,resetScope,changeSpeed,speeds,
    profileKey,preferredAudio,preferredSub,hasFileAudio,preferredSpeed
  }
}
