import { createMemoryHistory, createRouter, type RouteComponent } from 'vue-router'

type DesktopPage=RouteComponent | (()=>Promise<{default:RouteComponent}>)
interface DesktopPages {
  library:DesktopPage
  detail:DesktopPage
  player:DesktopPage
  settings:DesktopPage
}

export const loadPlayerPage=()=>import('@/views/PlayerPage.vue')

const pages:DesktopPages={
  library:()=>import('@/views/LibraryPage.vue'),
  detail:()=>import('@/views/MediaDetailPage.vue'),
  player:loadPlayerPage,
  settings:()=>import('@/views/SettingsView.vue')
}

/** Tauri 不改 WebView 地址，历史只保存页序号和设置分区，不写入文件路径或片源信息。 */
export function createDesktopRouter(views:DesktopPages=pages) {
  return createRouter({
    history:createMemoryHistory(),
    routes:[
      {path:'/',redirect:'/library/0'},
      {path:'/library/:entry(\\d+)',name:'library',component:views.library,
        children:[{path:'detail',name:'detail',component:views.detail}]},
      {path:'/library/:entry(\\d+)/detail/settings/:section(general|sources|playback|av|subs|updates)',
        components:{default:views.library,settings:views.settings},
        children:[{path:'',name:'detailSettings',component:views.detail}]},
      {path:'/library/:entry(\\d+)/settings/:section(general|sources|playback|av|subs|updates)',name:'settings',
        components:{default:views.library,settings:views.settings}},
      {path:'/player/:entry(\\d+)',name:'player',component:views.player}
    ]
  })
}
