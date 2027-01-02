param(
    [Parameter(Mandatory)]
    [ValidateSet('emulator-5572', 'emulator-5574')]
    [string]$Device,
    [switch]$RecoveryOnly,
    [switch]$OfflineOnly,
    [switch]$SeasonOnly,
    [switch]$MeteredOnly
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
    Write-Host "Android 17: $Suite"
    $lines = & adb -s $Device shell am instrument -w @Flags -e class "dev.waveflow.android.$Suite" $runner
    $status = $LASTEXITCODE
    $report = $lines -join [Environment]::NewLine
    if ($status -ne 0 -or $report -notmatch "OK \($Count tests?\)") {
        $details = $lines | Where-Object { $_ -match '(Exception|Error):|at dev\.waveflow\.android\..*Test\.kt:' } |
            Select-Object -First 4
        throw "$Suite failed (adb exit $status): $($details -join ' ')$([Environment]::NewLine)$report"
    }
}

$expected = if ($Device -eq 'emulator-5574') { 'WaveFlow_Series_37' } else { 'WaveFlow_API37' }
$name = adb -s $Device emu avd name | Select-Object -First 1
if (!$name -or $name.Trim() -ne $expected -or (Invoke-Device getprop ro.kernel.qemu) -ne '1' -or
    (Invoke-Device getprop ro.build.version.sdk) -ne '37' -or (Invoke-Device getprop sys.boot_completed) -ne '1') {
    throw 'Requires the dedicated Android 17 (API 37) emulator.'
}
foreach ($service in 'activity', 'package', 'settings', 'connectivity') {
    if ((Invoke-Device service check $service) -ne "Service ${service}: found") {
        throw "Emulator service unavailable: $service"
    }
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

<# 已保存登录的账号在强停后由新进程自动续传；主机只负责等待残片就绪后强停。 #>
function Test-SavedRecovery {
    $key = [Guid]::NewGuid().ToString('N')
    $adbPath = (Get-Command adb).Source
    $process = Start-Process -FilePath $adbPath -PassThru -WindowStyle Hidden -ArgumentList @(
        '-s', $Device, 'shell', 'am', 'instrument', '-w', '-e', 'savedRecovery', $key,
        '-e', 'class', 'dev.waveflow.android.SavedRecoveryTest#interruptSaved', $runner
    )
    $ready = $false
    try {
        for ($attempt = 0; $attempt -lt 45; $attempt++) {
            Start-Sleep -Milliseconds 500
            $files = Invoke-Device run-as $package ls cache
            if ($files -contains "saved-$key") {
                $ready = $true
                break
            }
        }
    } finally {
        Invoke-Device am force-stop $package
        if (!$process.WaitForExit(10000)) {
            $process.Kill()
        }
    }
    if (!$ready) {
        throw 'The saved-account transfer did not reach the interruption point.'
    }
    Invoke-Suite 'SavedRecoveryTest#resumeSaved' 1 @('-e','savedRecovery',$key)
}

<# 只临时调整专用模拟器的默认 Wi-Fi，测试进程被中止时由宿主机兜底恢复。 #>
function Test-MeteredWifi {
    $before = @(Invoke-Device cmd netpolicy list wifi-networks)
    if (!$before.Count -or ($before | Where-Object { $_ -ne 'AndroidWifi;none' })) {
        throw 'Requires the default AndroidWifi network without a metering override.'
    }
    try {
        $flags = @('-e','meteredWifi','true')
        Invoke-Suite 'RecoveryTest#pauseMeteredWifi' 1 $flags
        Invoke-Suite 'SavedRecoveryTest#savedAccountResumesOnFreeWifi' 1 $flags
        Invoke-Suite 'SavedRecoveryTest#backgroundWifiWaitsForForeground' 1 $flags
        Invoke-Suite 'SavedRecoveryTest#manualPauseStaysPaused' 1 $flags
        Invoke-Suite 'SavedRecoveryTest#resumeAcrossSavedServers' 1 $flags
    } finally {
        if ((Invoke-Device cmd netpolicy list wifi-networks) -contains 'AndroidWifi;true') {
            Invoke-Device cmd netpolicy set metered-network AndroidWifi undefined
        }
        $after = @(Invoke-Device cmd netpolicy list wifi-networks)
        if (($after -join ',') -ne ($before -join ',')) {
            throw 'AndroidWifi metering settings were not restored.'
        }
    }
}

if ($SeasonOnly -and ($RecoveryOnly -or $MeteredOnly -or $OfflineOnly)) {
    throw 'Use -SeasonOnly by itself.'
}
Invoke-Suite 'JourneyEnvironmentTest#isolatedBeforeLaunch' 1 @('-e','isolated','true')
if (!$RecoveryOnly -or $MeteredOnly) {
    $permissions = Invoke-Device dumpsys package $package
    foreach ($permission in @('ACCESS_LOCAL_NETWORK', 'POST_NOTIFICATIONS')) {
        if (!($permissions -match "android\.permission\.${permission}: granted=true")) {
            throw "Grant $permission to $package on $Device before running the download journey (see apps/android/README.md)."
        }
    }
}
if ($MeteredOnly) {
    Test-MeteredWifi
    return
}
if (!$SeasonOnly) {
    Test-ProcessRecovery
    Test-SavedRecovery
}
if ($RecoveryOnly) {
    return
}
Invoke-Device test -s /sdcard/Download/WaveFlow-fixture.mp4
$failure = $null
$restoreFailures = @()
try {
    if (!$SeasonOnly) {
        Test-MeteredWifi
    }
    if (!$OfflineOnly -and !$SeasonOnly) {
        Invoke-Suite 'PreviewUpdateTest' 4 @()
        Invoke-Suite 'ProviderTest' 5 @('-e','isolated','true')
    }
    if (!$SeasonOnly) {
        Invoke-Suite 'WatchSyncTest' 3 @('-e','isolated','true','-e','reconnect','true')
    }
    if ($OfflineOnly -or $SeasonOnly) {
        Invoke-Suite 'PlaybackEndTest#damagedNextEpisode' 1 @('-e','isolated','true')
    } else {
        Invoke-Suite 'LibraryPlaybackTest' 8 @()
        Invoke-Suite 'LibraryStateTest#playbackQuality' 1 @('-e','isolated','true')
        Invoke-Suite 'PlaybackEndTest' 2 @('-e','isolated','true')
        Invoke-Suite 'PlaybackSessionTest' 1 @('-e','isolated','true')
        Invoke-Suite 'PlayerLayoutTest#gestureShortcuts' 1 @('-e','isolated','true')
        Invoke-Suite 'PlayerLayoutTest#rateMenu' 1 @('-e','isolated','true')
        Invoke-Suite 'HomeCacheTest' 4 @()
        Invoke-Suite 'SubtitleSearchTest' 9 @('-e','fixture','true','-e','isolated','true')
        Invoke-Suite 'CollectionTest' 3 @('-e','isolated','true')
        Invoke-Suite 'StreamRecoveryTest' 6 @('-e','fixture','true','-e','isolated','true')
        Invoke-Suite 'PosterMotionTest' 1 @('-e','isolated','true')
        foreach ($case in 'rangeReadsRemainOnDevice','indexProbeResumesAtRequestedByte','stalledProbeDoesNotBlockIndex','abandonedReaderDoesNotBlockSeek','interruptedRangeAndFalseEnd','failedSeekAndResume','onlineQualityMenu') {
            Invoke-Suite "PlaybackPerformanceTest#$case" 1 @('-e','isolated','true')
        }
        adb -s $Device shell test -s /sdcard/Download/WaveFlow-Letterbox.mkv
        if ($LASTEXITCODE -eq 0) {
            Invoke-Suite 'PlayerLayoutTest#playbackTools' 1 @('-e','isolated','true')
        }
    }
    Invoke-Suite 'FnDownloadTest' 3 @('-e','fixture','true','-e','screenOff','true','-e','dropWifi','true','-e','keepSeason','true')
    Invoke-Device am force-stop $package
    Invoke-Device cmd connectivity airplane-mode enable
    Invoke-Device svc wifi disable
    Start-Sleep -Seconds 2
    Invoke-Suite 'OfflineSeasonTest#resumeAndChangeEpisode' 1 @('-e','offlineSeason','true')
    adb -s $Device shell test -s /sdcard/Download/WaveFlow-Tracks.mkv
    if ($LASTEXITCODE -eq 0) {
        Invoke-Suite 'PlaybackTracksTest' 1 @('-e','tracks','true')
    }
} catch {
    $failure = $_
} finally {
    foreach ($action in @(
        { Invoke-Device cmd connectivity airplane-mode disable }
        { Invoke-Device svc wifi enable }
        { Invoke-Device input keyevent KEYCODE_WAKEUP }
        { Invoke-Device wm dismiss-keyguard }
    )) {
        try {
            & $action
        } catch {
            $restoreFailures += $_.Exception.Message
        }
    }
}
if ($restoreFailures.Count) {
    throw "$failure$([Environment]::NewLine)Emulator cleanup failed: $($restoreFailures -join '; ')"
}
if ($failure) {
    throw $failure
}
