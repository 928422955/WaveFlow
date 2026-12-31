export default {
  goBack:'上一頁',
  goForward:'下一頁',
  remaining:'剩餘 {time}',
  home:'首頁',
  noOverview:'媒體庫尚未提供簡介',
  noFavorites:'還沒有收藏',
  quickPlay:'直接播放',
  minimize:'最小化',
  maximize:'最大化或還原',
  closeWindow:'關閉視窗',
  subStyle:'樣式與同步',
  findSubs:'搜尋字幕',
  subHint:'輸入片名或 IMDb 編號',
  noLanguage:'沒有符合目前語言的字幕，可切換語言。',
  subNotice:'線上搜尋會查詢媒體伺服器，並將片名或編號、季集號傳送至網路字幕服務。',
  subFile:'載入字幕檔案',
  episodeNo:'第 {number} 集',
  subLanguage:'字幕語言',
  subFormat:'字幕格式',
  allFormats:'所有格式',
  noFormat:'沒有符合的 {format} 字幕',
  noTracks:'沒有內嵌字幕',
  error:{
      differentAccount:'請使用原帳號登入。其他帳號請另增媒體來源。',
      quota:'字幕服務請求過多，請稍後再試。',invalid:'請檢查位址或檔案格式。',auth:'登入失敗或工作階段已失效，請檢查帳號後重新連接。',network:'無法連接，請檢查網路和服務位址。',missing:'無法存取檔案或資料夾，請檢查路徑與權限。',server:'伺服器未接受請求，請檢查位址和通訊協定。',protocol:'無法辨識伺服器回應。',
      storage:'無法讀寫本機設定。',credentials:'系統認證不可用，請重新新增來源。',engineMissing:'找不到 libmpv，請先安裝開發相依套件。',engineInit:'播放器初始化失敗。',engineAbi:'libmpv 介面版本不相容。',playback:'無法播放此資源，請檢查檔案、格式或網路連線。',surface:'無法建立影片畫面。',tooLarge:'目錄回應過大，請縮小目錄範圍。',other:'操作失敗，請重試。'
    }
} as const
