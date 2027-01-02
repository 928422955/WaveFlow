param(
    [Parameter(Mandatory)][ValidatePattern('^[a-zA-Z0-9._:-]+$')][string]$Serial,
    [ValidateSet('probe','transport','buffered','short','long','switch')][string]$Mode = 'probe',
    [ValidateSet('saved','auto','direct','copy','cpu')][string]$Decoder = 'saved',
    [string]$AndroidRoot = 'E:\Android'
)

$ErrorActionPreference = 'Stop'
$bridge = Join-Path $AndroidRoot 'Sdk\platform-tools\adb.exe'
$runner = 'dev.waveflow.android.debug.test/androidx.test.runner.AndroidJUnitRunner'
$test = 'dev.waveflow.android.LiveOriginalTest'
if ((& $bridge -s $Serial get-state) -ne 'device') { throw 'Device unavailable.' }

function Invoke-Original([string]$Stage, [string]$Method) {
    $result = & $bridge -s $Serial shell am instrument -w -r -e decoder $Decoder -e liveOriginal $Stage -e class "$test#$Method" $runner
    $metrics = @($result | Where-Object { $_ -match '^INSTRUMENTATION_STATUS: playbackMetrics=' })
    $metrics | ForEach-Object { $_.Substring($_.IndexOf('=') + 1) }
    $expected = switch ($Stage) { 'short' { 3 } 'switch' { 11 } default { 1 } }
    if ($LASTEXITCODE -ne 0 -or $metrics.Count -ne $expected -or !($result -match '^OK \(1 test\)')) {
        $reason = 'Test incomplete'
        foreach ($line in $result) {
            if ($line -match '\b(SYNC_ENABLED|LOCAL_ACCOUNT_COUNT=\d+|SHOW_NOT_IN_LIBRARY|SEASON_NOT_FOUND|NEED_MULTIPLE_EPISODES|NO_VERSION|NO_PICTURE|PLAYBACK_INTERRUPTED|PLAYER_RELEASE_TIMEOUT|PLAYBACK_TARGET_MISSED)\b') {
                $reason = $Matches[1]
                break
            }
        }
        throw "$Stage failed: $reason"
    }
}

Invoke-Original 'probe' 'available'
if ($Mode -eq 'probe') { return }
if ($Mode -eq 'transport') {
    Invoke-Original 'transport' 'transport'
    return
}
$launch = Start-Job -ArgumentList $bridge,$Serial -ScriptBlock {
    param($Adb,$Device)
    Start-Sleep -Milliseconds 2500
    & $Adb -s $Device shell am start -W -n dev.waveflow.android.debug/dev.waveflow.android.MainActivity
}
try {
    Invoke-Original $Mode.ToLowerInvariant() 'play'
} finally {
    Receive-Job $launch -Wait -AutoRemoveJob | Out-Null
}
