import common from './common'
import library from './library'
import playback from './playback'
import settings from './settings'
import sources from './sources'
import subtitles from './subtitles'

export default {
  ...common,
  ...library,
  ...playback,
  ...settings,
  ...sources,
  ...subtitles
} as const
