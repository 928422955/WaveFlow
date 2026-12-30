<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'

const tip=ref<HTMLElement>()
let anchor:HTMLElement|undefined
let timer=0
const events=new AbortController()

/** 点击、滚动或失焦立刻收起，不让提示滞留在切换后的页面。 */
function hide() {
  window.clearTimeout(timer)
  anchor=undefined
  tip.value?.hidePopover()
}

/** 用顶层气泡避开面板裁切，优先向上展开，靠近窗口边缘时收回。 */
function show() {
  const element=tip.value
  if (!element || !anchor?.isConnected || !anchor.getClientRects().length || !anchor.matches(':hover,:focus-visible')) {
    hide()
    return
  }
  const rect=anchor.getBoundingClientRect()
  element.textContent=[anchor.dataset.tip || anchor.getAttribute('aria-label'),anchor.dataset.key].filter(Boolean).join(' · ')
  element.showPopover()
  const left=rect.left+(rect.width-element.offsetWidth)/2
  const above=rect.top-element.offsetHeight-8
  element.style.left=Math.max(8,Math.min(left,innerWidth-element.offsetWidth-8))+'px'
  element.style.top=(above>=8?above:rect.bottom+8)+'px'
  timer=window.setTimeout(hide,2200)
}

/** 全局复用图标的无障碍标签；触控、原生标题和文本列表不重复弹出。 */
function enter(event:PointerEvent|FocusEvent) {
  if (!(event.target instanceof Element) || (event instanceof PointerEvent && event.pointerType==='touch')) {
    return
  }
  const button=event.target.closest<HTMLElement>('button[aria-label],summary[aria-label],[data-tip]')
  if (!button || button===anchor || button.title || button.matches('.cover-card,:disabled') ||
    (event.type==='focusin' && !button.matches(':focus-visible'))) {
    return
  }
  hide()
  anchor=button
  timer=window.setTimeout(show,event.type==='focusin'?80:320)
}

/** 在同个按钮的图标、文字之间移动时保留提示。 */
function leave(event:PointerEvent|FocusEvent) {
  if (anchor && !(event.relatedTarget instanceof Node && anchor.contains(event.relatedTarget))) {
    hide()
  }
}

onMounted(()=>{
  const options={capture:true,signal:events.signal}
  document.addEventListener('pointerover',enter,options)
  document.addEventListener('pointerout',leave,options)
  document.addEventListener('focusin',enter,options)
  document.addEventListener('focusout',leave,options)
  for (const name of ['pointerdown','keydown','scroll']) {
    document.addEventListener(name,hide,options)
  }
  window.addEventListener('blur',hide,options)
  window.addEventListener('resize',hide,options)
})
onBeforeUnmount(()=>{
  events.abort()
  hide()
})
</script>

<template>
  <div ref="tip" class="app-tip" popover="manual" role="tooltip"/>
</template>

<style scoped>
.app-tip {
  inset: auto;
  margin: 0;
  padding: 6px 10px;
  max-width: min(300px,80vw);
  overflow-wrap: anywhere;
  border: none;
  border-radius: 9px;
  background: var(--menu);
  box-shadow: var(--lift);
  color: #fafafa;
  font-size: 12px;
  pointer-events: none;
  animation: hint-in .13s var(--ease);
}
@keyframes hint-in { from { opacity: 0; transform: translateY(2px) } }
</style>
