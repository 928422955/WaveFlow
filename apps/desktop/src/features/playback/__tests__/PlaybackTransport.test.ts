import { createSSRApp, h } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { createI18n } from 'vue-i18n'
import { expect, it } from 'vitest'
import { messages } from '@/i18n/locale'
import PlaybackTransport from '../components/PlaybackTransport.vue'

/** 仅渲染控制区，无需浏览器、窗口与原生播放器。 */
async function transport(queueSize:number,activeIndex:number,locale='zh-CN') {
  const app=createSSRApp({
    render:()=>h(PlaybackTransport,{queueSize,activeIndex,showPlay:true,disabled:false,backStep:10,forwardStep:30})
  })
  app.use(createI18n({legacy:false,locale,messages}))
  return renderToString(app)
}

it('单文件不展示前后集，快退和快进分别使用自己的步长',async()=>{
  const markup=await transport(1,0)
  expect(markup).not.toContain('queue-next')
  expect(markup).toContain('<span>10</span>')
  expect(markup).toContain('<span>30</span>')
  expect(markup).toContain(messages['zh-CN'].playing)
})

it('末集禁用下一集，不循环回首集，语言随应用切换',async()=>{
  expect(await transport(2,0,'en')).not.toMatch(/data-testid="queue-next"[^>]*disabled/)
  const last=await transport(2,1,'en')
  expect(last).toMatch(/data-testid="queue-next"[^>]*disabled/)
  expect(last).toContain(messages.en.next)
})
