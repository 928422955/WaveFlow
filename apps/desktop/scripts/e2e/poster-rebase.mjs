import { assert, by, checks, page, setStage, until } from './runtime.mjs'

function inspect(rail,target) {
  const bounds=rail.getBoundingClientRect()
  const cards=[...rail.querySelectorAll('.cover-card')].map(card=>{
    const rect=card.getBoundingClientRect()
    const index=Number(card.querySelector('.caption').textContent.match(/^Film (\d+)$/)?.[1])
    return {index,left:rect.left-bounds.left,right:rect.right-bounds.left,focus:card===document.activeElement}
  })
  const match=cards.find(card=>card.index===target)
  return {
    target,width:bounds.width,offset:rail.scrollLeft,
    visible:cards.filter(card=>card.left>=0 && card.right<=bounds.width).map(card=>card.index),
    left:match?.left,focus:cards.find(card=>card.focus)?.index
  }
}

export async function stressPosterRail(rail) {
  const size=await page.evaluate(()=>({width:innerWidth,height:innerHeight}))
  let seed=395
  for (let round=0;round<30;round++) {
    seed=seed*16807%2147483647
    const target=round===0?95:80+seed%26
    const density=['compact','large','regular'][round%3]
    setStage('poster-rebase-'+round+'-'+density)
    await rail.evaluate(element=>{element.scrollLeft=0})
    checks.push({round,initial:await rail.evaluate(inspect,0)})
    await until(async()=>(await rail.evaluate(inspect,0)).visible.includes(0))
    await by('home-layout').click()
    await by('poster-'+density).click()
    await page.keyboard.press('Escape')
    await by('layout-editor').waitFor({state:'hidden'})
    const width=size.width-(round%2)*100
    await page.evaluate(value=>window.__TAURI_INTERNALS__.invoke('plugin:window|set_size',
      {label:'main',value:{Logical:value}}),{...size,width})
    setStage('poster-width-'+round)
    await until(async()=>Math.abs(await page.evaluate(()=>innerWidth)-width)<=2)
    setStage('poster-jump-'+round)
    await rail.evaluate((element,index)=>{
      const [first,second]=element.querySelectorAll('.tile')
      element.scrollLeft=(second.getBoundingClientRect().left-first.getBoundingClientRect().left)*index
    },target)
    const read=()=>rail.evaluate(inspect,target)
    try {
      await until(async()=>(await read()).visible.includes(target))
      const card=rail.locator('.cover-card').filter({has:page.getByText('Film '+target,{exact:true})})
      await card.focus()
      const before=await read()
      assert.equal(before.focus,target)
      setStage('poster-return-'+round)
      await page.keyboard.press('Enter')
      await by('movie-detail').waitFor()
      await by('nav-back').click()
      await until(async()=>{
        const after=await read()
        return after.focus===target && after.visible.includes(target) && Math.abs(after.left-before.left)<2
      })
      checks.push({round,density,before,after:await read()})
    } catch (error) {
      console.error(JSON.stringify({round,density,actual:await read()}))
      throw error
    }
  }
}
