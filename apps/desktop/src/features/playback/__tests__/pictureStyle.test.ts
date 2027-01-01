import {expect,it} from 'vitest'
import {edges,stableCrop,parseLook} from '../model/pictureStyle'
it('recognizes stable, symmetric letterboxing, excludes dark fades, text and changing ratios',()=>{
  function sample(top:number,bottom=top,text=false){
    const data=new Uint8ClampedArray(200*100*4)
    for(let row=top;row<100-bottom;row++){
      data.fill(152,row*800,(row+1)*800)
    }
    if(text){data.fill(255,94*800,94*800+140)}
    return edges(data,200,100)
  }
  expect(stableCrop([sample(10),sample(10),sample(11),sample(50)])).toEqual({cropX:0,cropY:10})
  expect(stableCrop([sample(10),sample(10),sample(4)])).toBeUndefined()
  expect(sample(12,5)).toBeUndefined()
  expect(sample(10,10,true)).toBeUndefined()
  expect(parseLook('{"frame":{"zoom":-1}}')).toBeUndefined()
})
