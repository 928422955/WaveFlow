import { execFileSync } from 'node:child_process'
import { copyFileSync, mkdtempSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'

const [, , muxer, parent]=process.argv
if (!muxer || !parent) {
  throw new Error('Usage: node disc-fixture.mjs <tsMuxeR executable> <temporary directory>')
}
const folder=mkdtempSync(resolve(parent,'waveflow-disc-'))
const options={cwd:folder,windowsHide:true,stdio:['ignore','ignore','inherit']}

/** 只生成测试图和静音；两个播放列表的片长、章节和流编号都不同。 */
function makeTitle(name,seconds,size,playlist,stream) {
  execFileSync('ffmpeg',['-v','error','-f','lavfi','-i','testsrc2=s='+size+':r=24:d='+seconds,
    '-f','lavfi','-i','anullsrc=r=48000:d='+seconds,'-c:v','libx264','-preset','veryfast','-threads','2',
    name+'.h264','-c:a','ac3',name+'.ac3'],options)
  const chapters=name==='Film'?' --custom-chapters=00:00:00.000;00:00:10.000':''
  const meta=[
    'MUXOPT --blu-ray --mplsOffset='+playlist+' --m2tsOffset='+stream+chapters,
    'V_MPEG4/ISO/AVC, "'+name+'.h264", fps=24',
    'A_AC3, "'+name+'.ac3", lang=eng'
  ].join('\n')
  writeFileSync(resolve(folder,name+'.meta'),meta+'\n')
  execFileSync(resolve(muxer),[name+'.meta',name],options)
}

makeTitle('Film',25,'1280x720',7,11)
execFileSync(resolve(muxer),['Film.meta','Disc.iso'],options)
makeTitle('Extra',16,'640x360',8,12)
for (const file of ['PLAYLIST/00008.mpls','STREAM/00012.m2ts','CLIPINF/00012.clpi']) {
  copyFileSync(resolve(folder,'Extra/BDMV',file),resolve(folder,'Film/BDMV',file))
}
console.log(folder)
