import common from './common'
import cinemaTools from './cinemaTools'
import studio from './studio'
import picks from './picks'
import library from './library'
import playback from './playback'
import settings from './settings'
import sources from './sources'
import subtitles from './subtitles'

export default {
  cinemaTools,
  studio,
  picks,
  ...common,
  ...library,
  ...playback,
  ...settings,
  ...sources,
  ...subtitles
} as const
