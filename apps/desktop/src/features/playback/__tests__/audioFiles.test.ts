import { ref } from 'vue'
import { beforeEach,expect,it,vi } from 'vitest'
import { useAudioFiles } from '../composables/useAudioFiles'
import type { PlaybackState } from '../composables/usePlaybackState'
import { isAudioPath } from '@/shared/media/audioFiles'

const request=vi.hoisted(()=>vi.fn())
vi.mock('../services/playback',()=>({playbackRequest:request}))
vi.mock('@tauri-apps/plugin-dialog',()=>({open:vi.fn()}))

function session() {
  const playbackId=ref(4)
  const show=vi.fn()
  const files=useAudioFiles({ready:ref(true),playbackId,runtime:{closing:false},
    notice:ref({show}),t:(key:string)=>key} as unknown as PlaybackState)
  return {files,playbackId,show}
}

beforeEach(()=>{
  request.mockReset()
})

it('remounts the whole group with individual delays and new track ids, never on a new cut',async()=>{
  const {files,playbackId}=session()
  request.mockResolvedValueOnce(4).mockResolvedValueOnce(5).mockResolvedValueOnce(2).mockResolvedValueOnce(3)
  await files.change({path:'test.zh.aac'})
  files.current()!.delay=-0.2
  await files.change({path:'test.en.ac3'})
  files.current()!.delay=0.4
  files.select(4)
  files.reset(true)
  playbackId.value++
  await files.restore()
  expect(request.mock.calls.slice(-2)).toEqual([
    ['audio_sidecar',{generation:5,path:'test.zh.aac',select:true,delay:-0.2}],
    ['audio_sidecar',{generation:5,path:'test.en.ac3',select:false,delay:0.4}]
  ])
  expect(files.current()?.delay).toBe(-0.2)
  files.select(3)
  expect(files.current()?.delay).toBe(0.4)
  files.reset(false)
  await files.restore()
  expect(files.mounted.value.size).toBe(0)
  expect(request).toHaveBeenCalledTimes(4)
})

it('keeps the original audio when the selected file disappears on a quality change',async()=>{
  const {files,playbackId,show}=session()
  request.mockResolvedValueOnce(4).mockResolvedValueOnce(5).mockRejectedValueOnce('invalid').mockResolvedValueOnce(2)
  await files.change({path:'a.flac'})
  await files.change({path:'b.dts'})
  files.select(4)
  files.reset(true)
  playbackId.value++
  await files.restore()
  expect(files.current()).toBeUndefined()
  expect([...files.mounted.value.keys()]).toEqual([2])
  expect(show).toHaveBeenLastCalledWith(expect.anything(),'audioFileError')
})

it('discards late opens immediately when a new episode starts, before it has a new playback id',async()=>{
  const {files,show}=session()
  let complete!:(id:number)=>void
  request.mockImplementationOnce(()=>new Promise<number>(resolve=>{complete=resolve}))
  const pending=files.change({path:'late.m4a'})
  files.reset(false)
  complete(7)
  await pending
  expect(files.current()).toBeUndefined()
  expect(show).not.toHaveBeenCalled()
})

it('accepts only audio file extensions, ignoring case',()=>{
  expect(['AAC','m4a','ac3','DTS','FlAc'].every(ext=>isAudioPath('file.'+ext))).toBe(true)
  expect(['aac','file.flac.mp4','file.ass','file.ac3/other','file'].some(isAudioPath)).toBe(false)
})
