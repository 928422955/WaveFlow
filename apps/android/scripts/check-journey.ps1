param(
    [Parameter(Mandatory)]
    [ValidatePattern('^emulator-[0-9]+$')]
    [string]$Device,
    [switch]$RecoveryOnly
)

$ErrorActionPreference = 'Stop'
$package = 'dev.waveflow.android.debug'
$runner = "$package.test/androidx.test.runner.AndroidJUnitRunner"

<# 全程绑定同一台模拟器，任何 ADB 错误都不继续下一阶段。 #>
function Invoke-Device {
    $result = & adb -s $Device shell @args
    if ($LASTEXITCODE -ne 0) {
        throw "adb shell failed: $($args[0])"
    }
    return $result
}

<# AndroidJUnitRunner 即使断言失败也可能返回零退出码，必须检查实际结果。 #>
function Invoke-Suite([string]$Suite, [int]$Count, [string[]]$Flags) {
    $lines = Invoke-Device am instrument -w @Flags -e class "dev.waveflow.android.$Suite" $runner
    $report = $lines -join [Environment]::NewLine
    if ($report -notmatch "OK \($Count tests?\)") {
        $details = $lines | Where-Object { $_ -match '(Exception|Error):|at dev\.waveflow\.android\..*Test\.kt:' } |
            Select-Object -First 4
        throw "$Suite failed: $($details -join ' ')$([Environment]::NewLine)$report"
    }
}

if ((Invoke-Device getprop ro.kernel.qemu) -ne '1' -or (Invoke-Device getprop ro.build.version.sdk) -ne '37') {
    throw 'Requires the dedicated Android 17 (API 37) emulator.'
}
if ((Invoke-Device settings get global airplane_mode_on) -ne '0' -or
    (Invoke-Device settings get global wifi_on) -ne '1' -or
    (Invoke-Device settings get global mobile_data) -ne '1') {
    throw 'Start with Wi-Fi and simulated mobile data enabled and airplane mode off.'
}
<# 等当前任务已经写出残片再强停；第二个进程在同一端口重建回环桩。 #>
function Test-ProcessRecovery {
    $key = [Guid]::NewGuid().ToString('N')
    Invoke-Device am instrument -e recovery $key -e class 'dev.waveflow.android.RecoveryTest#interrupt' $runner
    $ready = $false
    try {
        for ($attempt = 0; $attempt -lt 45; $attempt++) {
            Start-Sleep -Milliseconds 500
            $files = Invoke-Device run-as $package ls cache
            if ($files -contains $key) {
                $ready = $true
                break
            }
        }
    } finally {
        Invoke-Device am force-stop $package
    }
    if (!$ready) {
        throw 'The transfer did not reach the interruption point.'
    }
    Invoke-Suite 'RecoveryTest#resume' 1 @('-e','recovery',$key)
    Invoke-Suite 'RecoveryTest#recoverSyncedFileOnly' 1 @()
}

Test-ProcessRecovery
if ($RecoveryOnly) {
    return
}
Invoke-Device test -s /sdcard/Download/WaveFlow-fixture.mp4
try {
    Invoke-Suite 'PreviewUpdateTest' 4 @()
    Invoke-Suite 'ProviderTest' 4 @()
    Invoke-Suite 'WatchSyncTest' 2 @('-e','isolated','true')
    Invoke-Suite 'LibraryPlaybackTest' 6 @()
    Invoke-Suite 'PlaybackEndTest' 1 @('-e','isolated','true')
    Invoke-Suite 'PlaybackSessionTest' 1 @('-e','isolated','true')
    Invoke-Suite 'PlayerLayoutTest#gestureShortcuts' 1 @('-e','isolated','true')
    Invoke-Suite 'HomeCacheTest' 2 @()
    Invoke-Suite 'SubtitleSearchTest' 6 @('-e','fixture','true')
    Invoke-Suite 'CollectionTest' 3 @('-e','isolated','true')
    Invoke-Suite 'StreamRecoveryTest' 2 @('-e','fixture','true','-e','isolated','true')
    adb -s $Device shell test -s /sdcard/Download/WaveFlow-Letterbox.mkv
    if ($LASTEXITCODE -eq 0) {
        Invoke-Suite 'PlayerLayoutTest#playbackTools' 1 @('-e','isolated','true')
    }
    Invoke-Suite 'FnDownloadTest' 2 @('-e','fixture','true','-e','screenOff','true','-e','dropWifi','true','-e','keepSeason','true')
    Invoke-Device am force-stop $package
    Invoke-Device cmd connectivity airplane-mode enable
    Invoke-Device svc wifi disable
    Start-Sleep -Seconds 2
    Invoke-Suite 'OfflineSeasonTest#resumeAndChangeEpisode' 1 @('-e','offlineSeason','true')
    adb -s $Device shell test -s /sdcard/Download/WaveFlow-Tracks.mkv
    if ($LASTEXITCODE -eq 0) {
        Invoke-Suite 'PlaybackTracksTest' 1 @('-e','tracks','true')
    }
} finally {
    Invoke-Device cmd connectivity airplane-mode disable
    Invoke-Device svc wifi enable
    Invoke-Device input keyevent KEYCODE_WAKEUP
    Invoke-Device wm dismiss-keyguard
}
