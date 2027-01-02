import { type PlaybackControl } from './playbackControls'
import { type Quality } from './quality'
import { type SavedTitle, type Selection, type Snapshot } from '@/shared/media/domain'

export type PlaybackProps={item:Selection,queue:Selection[],account:SavedTitle[],dragging?:'video'|'subtitle'|'audio',intent?:'resume'|'restart'}
export type PlaybackEmit=((event:'close')=>void)&((event:'storageError')=>void)&((event:'renew')=>void)&((event:'change',item:Selection)=>void)&((event:'detach',enabled:boolean)=>void)
export type Panel='picture'|'speed'|'stats'|'tracks'|'contents'
export type PicturePage='colors'|'effects'|'frame'|'output'
export type PlaybackClock=Pick<Snapshot,'position'|'duration'|'ended'>
export type PlaybackCarry={position:number;paused:boolean;audio?:string;qualityId?:string;subHidden?:boolean;picture?:boolean}

export interface PlaybackCallbacks {
  wake():void
  action(type:string,value?:number|boolean,rememberChoice?:boolean):Promise<void>
  advanceIntro(snap:Snapshot):void
  seek(position:number,label?:string,kind?:'timeline'|'point',from?:number):Promise<void>
  step(offset:number):void
  rememberSubtitle(id:number):void
  submitControl(type:PlaybackControl,value:number|boolean):Promise<void>
  subtitleNotice(id:number,secondary?:boolean):void
  adjust(type:'audioDevice'|'secondarySubtitle'|'subPreset'|'aspect'|'sdr'|'sdrTransfer'|'channels'|'mode'|'nightMode'|'soundProfile'|'diagnostics'|'previousSubtitle'|'nextSubtitle'|'loopRange',value?:string|boolean|number|[string,string][]|[number,number]|null):Promise<boolean>
  remember():void
  start(requested?:string,carry?:PlaybackCarry,quality?:Quality,retry?:boolean):Promise<void>
  applySource(index:number,automatic?:boolean,secondary?:boolean):Promise<number|undefined>
  chooseSubtitle(id:number):void
  alignQuickMenu():void
  constrainFrame(rect:DOMRect):void
  toggle():Promise<void>
  showPanel(name:Panel):void
  closeContents():void
  jumpChapter(index:number):void
  jumpLine(next:boolean):Promise<void>
  toggleSubtitles():void
  adjustDelay(seconds:number):void
  markLoop(clear?:boolean):Promise<void>
  retryPlayback():void
  showPicturePage(page?:PicturePage):Promise<void>
  skipTime(forward:boolean):void
  switchMini():Promise<void>
  leave():Promise<void>
  fullscreen():Promise<void>
  rememberClock(snap:PlaybackClock):void
  syncInset():void
  resize():Promise<void>
  keydown(event:KeyboardEvent):Promise<void>
  restoreOnline(revision:number,field?:string):Promise<number|undefined>
  discover(revision:number,snap:Snapshot,saved:string|null,pendingSecondary?:number):Promise<void>
  reconnect(revision:number):void
}
