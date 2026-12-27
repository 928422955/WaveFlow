import { execFileSync, spawnSync } from 'node:child_process'
import { mkdirSync, writeFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import './fixture.mjs'

const root=fileURLToPath(new URL('../../../',import.meta.url))
const seconds=Number(process.env.WAVEFLOW_SOAK_SECONDS??120)
if (!Number.isInteger(seconds) || seconds<30 || seconds>14400) {
  throw new Error('WAVEFLOW_SOAK_SECONDS: 30..14400')
}

/** 按 SRT 规范生成时间戳，时长限制在四小时以内。 */
function timestamp(value) {
  return new Date(value*1000).toISOString().slice(11,19)+',000'
}

/** 将同一段静音样片无损循环，生成每十秒可判定一次的字幕窗口。 */
function generateTimeline() {
  mkdirSync(new URL('../../../.local/soak/',import.meta.url),{recursive:true})
  let cues=''
  for (let offset=0;offset<seconds+5;offset+=10) {
    cues+=(offset/10+1)+'\n'+timestamp(offset+1)+' --> '+timestamp(offset+6)+'\nWaveFlow '+offset+'\n\n'
  }
  writeFileSync(new URL('../../../.local/soak.srt',import.meta.url),cues)
  execFileSync('ffmpeg',['-hide_banner','-v','error','-y','-stream_loop','-1','-i','.local/fixture/WaveFlow 01.mkv','-i','.local/soak.srt','-t',String(seconds+5),'-map','0:v','-map','0:a:0','-map','1:s','-map_chapters','-1','-c','copy','-metadata:s:s:0','language=zho','-disposition:s:0','default','.local/soak/soak.mkv'],{cwd:root,stdio:'inherit'})
}

generateTimeline()
process.env.WAVEFLOW_SOAK_SECONDS=String(seconds)
const run=spawnSync(process.execPath,[process.env.npm_execpath,'e2e'],{cwd:root,stdio:'inherit'})
process.exitCode=run.status??1
