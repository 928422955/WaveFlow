export type SourceKind = 'fn' | 'emby' | 'jellyfin' | 'local' | 'dav' | 'http' | 'dlna'

export interface Source {
  id:string
  name:string
  kind:SourceKind
  endpoint:string
}

export interface Credit {
  name:string
  role:string
  director:boolean
  id:string|null
  tag:string|null
}
export interface Item {
  artKey?:string
  parts?:number
  name:string
  key:string
  folder:boolean
  detail:string
  feature?:{
    movieIds?:{imdb:string|null,tmdb:number|null}
    showIds?:{imdb:string|null,tmdb:number|null}
    filmSet?:string
    credits?:Credit[]
    studios?:string[]
    countries?:string[]
    ageRating?:string
    premiered?:string
    remote?:RemoteProgress
    seriesName?:string
    seasonKey?:string
    seasonNumber?:number
    parts?:number
    tags:[string,string]
    overview:string
    genres:string[]
    rating:number|null
    minutes:number|null
    cover:boolean
    backdrop:boolean
  }
}
export interface RemoteProgress {
  position:number
  duration:number
  finished:boolean
  version?:string|null
  updated?:string|null
}
export interface Version {
  id:string
  size?:number|null
  info?:{
    filename:string|null
    container:string|null
    added:string|null
    bitDepth:number|null
    range:string|null
    fps:number|null
    audio:string[]
    subtitles:string[]
  }|null
  title:string
  active:boolean
  width?:number|null
  height?:number|null
  bitrate?:number|null
  codec?:string|null
}

export type Details=[NonNullable<Item['feature']>,Version[]]
export type Card=Item & {sourceId?:string,setName?:string,backs?:Card[],saved?:SavedTitle,versions?:Version[],selectedVersion?:string}
export interface SearchHit {
  id:string
  parent:string
  item:Item
  series:string|null
}
export interface Track {
  external?:boolean
  calibrated?:boolean
  codec?:string
  channels?:number|null
  id:number
  kind:'audio'|'sub'
  title:string
  lang:string
  selected:boolean
  forced:boolean
}

export type SourceSubtitle=Pick<Track,'title'|'lang'|'forced'>
export interface CachedSubtitle {
  provider?:'open'|'remote'|'xunlei'
  path?:string
  id:number
  index:number
  name:string
}

export interface Snapshot {
  audioRevision?:number
  network?:boolean
  staleOpening?:boolean
  syncFailed?:boolean
  signal?:{
    container:string
    fileSize:number|null
    videoBitrate:number|null
    audioBitrate:number|null
    audioChannels:string
    audioRate:number|null
    cacheEnd:number|null
    cacheSeconds:number|null
    network:boolean
    transcoding:boolean
    fps:number|null
    estimatedFps:number|null
    displayHz:number|null
    targetTransfer:string
    targetPrimaries:string
    inputLevels?:string
    outputLevels?:string
    targetTrc:string
    brightness:number
    contrast:number
    saturation:number
    channelMode:string
    nightMode:boolean
    soundProfile?:string
    aspect:number|null
    panscan:number|null
    pixelFormat:string
    primaries:string
    transfer:string
    sdrShader?:boolean
    audioOutput:string
    speakers:string
    sampleRate:number|null
    bytesPerSecond:number|null
  }
  loaded:boolean
  failed:boolean
  paused:boolean
  buffering:boolean
  seeking:boolean
  ended:boolean
  position:number
  duration:number
  volume:number
  muted:boolean
  speed:number
  subDelay:number
  audioDelay:number
  diagnostics:boolean
  subScale:number
  subPosition:number
  subInset:number
  subEnabled:boolean
  secondarySubtitle?:number
  tracks:Track[]
  codec:string
  decoder:string
  renderer:string
  width:number
  height:number
  dropped:number
  decoderDropped:number
  avsync:number|null
  cache:number
  subtitleVisible:boolean
  fullscreenRequest:boolean
  cursor:[number,number]|null
}
export interface Selection {
  id:string|null
  key:string
  name:string
  autoplayBlocked?:boolean
  episode?:number
  season?:string
  seriesName?:string
  seasonNumber?:number
  artKey?:string
  tags?:[string,string]
  version?:string
}

export interface SavedTitle extends Selection {
  remoteOnly?:boolean
  id:string
  position:number
  duration:number
  pinned:boolean
  finished?:boolean
  updatedAt?:number
}

export interface Indexed {
  corrected?:boolean
  title:string
  year:number|null
  season:number|null
  episode:number|null
  item:Item
}
