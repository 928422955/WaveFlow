import { spawnSync } from 'node:child_process'
import { mkdirSync, writeFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

const folder = fileURLToPath(new URL('../../../.local/fixture/',import.meta.url))
mkdirSync(folder, { recursive:true })

/** 生成不含真实影片的稳定时轴，供轨道选择、暂停和定位断言使用。 */
function generate() {
  const chapters=[';FFMETADATA1']
  for (const [index,title] of ['Open water','The harbour','Nightfall'].entries()) {
    chapters.push('[CHAPTER]','TIMEBASE=1/1000','START='+index*10000,'END='+(index+1)*10000,'title='+title)
  }
  writeFileSync(folder+'chapters.txt',chapters.join('\n')+'\n')
  for (const language of ['zh','en']) {
    writeFileSync(folder + language + '.srt', '1\n00:00:00,300 --> 00:00:13,000\n' + language + ' • WaveFlow\n\n2\n00:00:16,000 --> 00:00:25,000\nWaveFlow 02\n')
  }
  const result = spawnSync('ffmpeg', [
    '-v','error','-y','-f','lavfi','-i','testsrc2=s=1280x720:r=24:d=30',
    '-f','lavfi','-i','anullsrc=cl=stereo:r=48000:d=30','-i','zh.srt','-i','en.srt',
    '-f','ffmetadata','-i','chapters.txt','-map_chapters','4',
    '-map','0:v','-map','1:a','-map','1:a','-map','2','-map','3',
    '-c:v','libx264','-preset','ultrafast','-g','48','-c:a','aac','-c:s','srt',
    '-metadata:s:a:0','language=eng','-metadata:s:a:1','language=jpn',
    '-metadata:s:s:0','language=zho','-metadata:s:s:1','language=eng',
    'WaveFlow 01.mkv'
  ], { cwd:folder, stdio:'inherit' })
  if (result.status !== 0) {
    throw result.error ?? new Error('ffmpeg: fixture generation failed')
  }
}
generate()
