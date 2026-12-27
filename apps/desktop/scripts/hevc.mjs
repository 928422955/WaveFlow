import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import './fixture.mjs'

const root=fileURLToPath(new URL('../../../',import.meta.url))

/** 使用本机 NVENC 生成静音 HEVC Main 10 测试片，不下载外部样本。 */
function createFixture() {
  const job=spawnSync('ffmpeg',[
    '-hide_banner','-v','error','-y','-f','lavfi','-i','testsrc2=size=3840x2160:rate=24:duration=24',
    '-f','lavfi','-i','anullsrc=cl=stereo:r=48000:d=24','-i','.local/fixture/zh.srt','-map','0:v','-map','1:a','-map','2:s',
    '-pix_fmt','p010le','-c:v','hevc_nvenc','-profile:v','main10','-preset','p2','-b:v','18M','-c:a','aac','-c:s','srt','.local/4k.mkv'
  ],{cwd:root,stdio:'inherit'})
  if (job.status!==0) {
    throw job.error??new Error('HEVC NVENC unavailable')
  }
}

createFixture()
process.env.WAVEFLOW_4K='1'
const run=spawnSync(process.execPath,[process.env.npm_execpath,'e2e'],{cwd:root,stdio:'inherit'})
process.exitCode=run.status??1
