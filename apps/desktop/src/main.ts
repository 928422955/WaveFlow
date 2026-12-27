import { createApp, h } from 'vue'
import { MotionConfig } from 'motion-v'
import { createI18n } from 'vue-i18n'
import App from './App.vue'
import { interfaceLocale, messages } from './locale'
import './style.css'

const preferred = localStorage.getItem('locale') ?? navigator.language
const locale = interfaceLocale(preferred)
const i18n=createI18n({legacy:false,locale,fallbackLocale:'en',messages})
const transition={type:'spring',stiffness:460,damping:37,mass:0.85,opacity:{duration:0.15}}
createApp({render:()=>h(MotionConfig,{transition,reducedMotion:'user'},()=>h(App))}).use(i18n).mount('#app')
