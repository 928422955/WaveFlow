import { execFileSync } from 'node:child_process'
import { copyFileSync, mkdirSync, rmSync, statfsSync, unlinkSync, writeFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

const root=fileURLToPath(new URL('../../../',import.meta.url))
const seconds=Number(process.env.WAVEFLOW_GPU_SECONDS??180)
const deadline=Number(process.env.WAVEFLOW_STOP_EPOCH??0)
const settings={cwd:root,stdio:'inherit',windowsHide:true}

/** 生成连续时间码；每十秒移动一次字幕起点，避免周期性偏差被固定窗口掩盖。 */
function timeline() {
  let cues=''
  for (let offset=0;offset<seconds+5;offset+=10) {
    const index=offset/10
    const start=offset+1+index%3
    const end=offset+6+index%2
    cues+=(index+1)+'\n'+timestamp(start)+' --> '+timestamp(end)+'\nWaveFlow '+index+'\n\n'
  }
  writeFileSync(new URL('../../../.local/timeline.srt',import.meta.url),cues)
}

/** 把四小时以内的秒数转换为 SRT 整秒时间。 */
function timestamp(value) {
  return new Date(value*1000).toISOString().slice(11,19)+',000'
}

/** 短素材只编码一次，复用视频包并单独生成完整音轨，整个测试只打开一次文件。 */
function generate() {
  mkdirSync(new URL('../../../.local/',import.meta.url),{recursive:true})
  timeline()
  const flags=['-v','error','-nostdin','-y']
  execFileSync('ffmpeg',[...flags,'-f','lavfi','-i','testsrc2=size=1280x720:rate=24:duration=12',
    '-vf','scale=3840:2160:flags=bilinear,format=p010le','-c:v','hevc_nvenc','-profile:v','main10',
    '-preset','p2','-b:v','4M','-maxrate','5M','-bufsize','8M','-g','48','.local/timeline-base.mkv'],settings)
  execFileSync('ffmpeg',[...flags,'-stream_loop','-1','-i','.local/timeline-base.mkv',
    '-f','lavfi','-i','anullsrc=cl=stereo:r=48000','-i','.local/timeline.srt','-t',String(seconds+5),
    '-map','0:v','-map','1:a','-map','2:s','-c:v','copy','-c:a','aac','-c:s','srt',
    '-metadata:s:s:0','language=zho','.local/timeline.mkv'],settings)
}

/** 预留生成时间，不在时间预算不足时开始新的长测。 */
function checkBudget() {
  if (!Number.isInteger(seconds) || seconds<30 || seconds>14400 || !Number.isSafeInteger(deadline)) {
    throw new Error('Invalid timeline duration or deadline')
  }
  if (deadline && Date.now()/1000+seconds+10>deadline) {
    throw new Error('Not enough time for the requested timeline')
  }
}

/** 使用独立测试副本，长播期间不占用 Cargo 增量构建的可执行文件。 */
function run() {
  const build=execFileSync('cargo',['test','-p','waveflow-core','--test','endurance','--no-run','--message-format=json'],{
    ...settings,stdio:['ignore','pipe','inherit'],encoding:'utf8',maxBuffer:16*1024*1024
  })
  const binary=build.trim().split('\n').map(line=>JSON.parse(line)).find(entry=>entry.target?.name==='endurance' && entry.executable)
  if (!binary) {
    throw new Error('Missing endurance executable')
  }
  const copy=fileURLToPath(new URL('../../../.local/timeline-'+process.pid+'.exe',import.meta.url))
  copyFileSync(binary.executable,copy)
  try {
    execFileSync(copy,['--ignored','--nocapture'],{
      ...settings,env:{...process.env,WAVEFLOW_TIMELINE:'1',WAVEFLOW_GPU_SECONDS:String(seconds)}
    })
  } finally {
    unlinkSync(copy)
  }
}

checkBudget()
const disk=statfsSync(root)
if (disk.bavail*disk.bsize<(seconds+5)*650000+512*1024*1024) {
  throw new Error('Insufficient space for the requested timeline')
}
try {
  generate()
  checkBudget()
  run()
} finally {
  rmSync(new URL('../../../.local/timeline.mkv',import.meta.url),{force:true})
}
