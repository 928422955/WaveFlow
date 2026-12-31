import { createApp, h } from 'vue'
import { createPinia } from 'pinia'
import { MotionConfig } from 'motion-v'
import { createI18n } from 'vue-i18n'
import { getCurrentWindow } from '@tauri-apps/api/window'
import App from './App.vue'
import { createDesktopRouter } from './router'
import { interfaceLocale, messages } from './i18n/locale'
import './styles/style.css'

const preferred = localStorage.getItem('locale') ?? navigator.language
const locale = interfaceLocale(preferred)
const i18n=createI18n({legacy:false,locale,fallbackLocale:'en',messages})
const transition={type:'spring',stiffness:460,damping:37,mass:0.85,opacity:{duration:0.15}}
if (getCurrentWindow().label==='pip') {
  void import('./features/playback/components/PictureInPicture.vue').then(({default:Overlay})=>{
    createApp(Overlay).use(i18n).mount('#app')
  })
} else {
  const router=createDesktopRouter()
  const app=createApp({render:()=>h(MotionConfig,{transition,reducedMotion:'user'},()=>h(App))})
  app.use(createPinia()).use(i18n).use(router)
  void router.isReady().then(()=>app.mount('#app'))
}
