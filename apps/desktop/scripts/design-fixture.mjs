import { readFileSync } from 'node:fs'

const films=[
  ['dune','沙丘 2',2024,'冒险','dunethumb'],
  ['hotel','布达佩斯大饭店',2014,'喜剧','grand'],
  ['whip','爆裂鼓手',2014,'音乐','drum'],
  ['inter','星际穿越',2014,'科幻'],
  ['robot','荒野机器人',2024,'动画','preview'],
  ['blade','银翼杀手 2049',2017,'科幻'],
  ['arrival','降临',2016,'科幻'],
  ['perfect','完美的日子',2023,'剧情'],
  ['lalaland','爱乐之城',2016,'音乐'],
  ['her','她',2013,'剧情'],
  ['knives','利刃出鞘',2019,'悬疑'],
  ['parasite','寄生虫',2019,'剧情'],
  ['drive','亡命驾驶',2011,'动作'],
  ['ford','极速车王',2019,'剧情']
]

/** 本地模拟服务专用的展示样本，图像名仅来自固定清单。 */
export function designFixture() {
  const images=new Map()
  /** 示例剧照仅从仓库读取，不经由外部服务。 */
  function art(name) {
    if (!images.has(name)) {
      images.set(name,readFileSync(new URL('../../../designs/WaveFlow-v2.assets/'+name+'.jpg',import.meta.url)))
    }
    return name
  }
  const entries=films.map(([id,name,year,genre,backdrop],index)=>({
    Id:id,Type:'Movie',Name:name,ProductionYear:year,Genres:[genre],CommunityRating:9-index/10,
    ImageTags:{Primary:art(id)},BackdropImageTags:backdrop?[art(backdrop)]:[],RunTimeTicks:72000000000,
    UserData:index<3?{PlaybackPositionTicks:12000000000*(index+1)}:undefined
  }))
  entries.push({Id:'show',Type:'Series',Name:'人生切割术',ProductionYear:2022,Genres:['悬疑','科幻'],
    CommunityRating:8.4,BackdropImageTags:[art('serie')],ImageTags:{Primary:art('severance')}})
  const episodes=['新鲜血液','半循环','永生','你真正的自己','美妙的野蛮'].map((name,index)=>({
    Id:'ep'+(index+1),Name:name,IndexNumber:index+1,Type:'Episode',RunTimeTicks:33600000000,
    Overview:'马克带领团队前往永恒馆，希望能说服海莉留下。与此同时，欧文与伯特相遇，让两个部门之间流传已久的故事有了另一种解释。',
    ImageTags:{Primary:art('s1e'+(index+1))},UserData:index===2?{PlaybackPositionTicks:13380000000}:undefined
  }))
  return {images,entries,episodes}
}
