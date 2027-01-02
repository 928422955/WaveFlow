param(
    [Parameter(Mandatory)][string]$Serial,
    [ValidateRange(2,120)][int]$Seconds = 15,
    [ValidateSet('dev.waveflow.android.benchmark','dev.waveflow.android.preview','dev.waveflow.android.debug','dev.waveflow.android')]
    [string]$Package = 'dev.waveflow.android.preview'
)
$ErrorActionPreference = 'Stop'
if ((adb -s $Serial shell getprop ro.build.version.sdk) -ne '37') {
    throw 'Select an Android 17 device.'
}
$emulated = (adb -s $Serial shell getprop ro.kernel.qemu) -eq '1' -or $Serial.StartsWith('emulator-')
$frames = @{}

<# 按系统帧时间线合并重复窗口，保留最晚完成时间，不重置设备统计。 #>
function Read-Frames([long]$After) {
    $lines = adb -s $Serial shell dumpsys gfxinfo $Package framestats
    if ($LASTEXITCODE) { throw 'Cannot read framestats.' }
    $columns = @{}
    foreach ($line in $lines) {
        if ($line.StartsWith('Flags,')) {
            $columns = @{}
            foreach ($column in $line.TrimEnd(',').Split(',')) {
                $columns[$column] = $columns.Count
            }
            continue
        }
        if (!$columns.Count -or $line -notmatch '^0,') { continue }
        $fields = $line.Split(',')
        $start = [long]$fields[$columns.IntendedVsync]
        $end = [long]$fields[$columns.FrameCompleted]
        $deadline = [long]$fields[$columns.FrameDeadline]
        if ($start -le $After -or $end -le $start -or $end -eq [long]::MaxValue -or $deadline -le $start) { continue }
        $previous = $frames[$start]
        if (!$previous -or $end -gt $previous.End) {
            $frames[$start] = [pscustomobject]@{ End=$end; Ms=($end-$start)/1e6; Missed=$end -gt $deadline }
        }
    }
}

<# 用最近秩计算分位数，短样本不做插值。 #>
function Get-Percentile([double]$Fraction) {
    return [math]::Round($times[[math]::Ceiling($times.Count*$Fraction)-1], 2)
}

Read-Frames 0
$baseline = [long]($frames.Keys | Sort-Object -Descending | Select-Object -First 1)
$frames.Clear()
$clock = [Diagnostics.Stopwatch]::StartNew()
do {
    Start-Sleep -Milliseconds 550
    Read-Frames $baseline
} while ($clock.Elapsed.TotalSeconds -lt $Seconds)
if (!$frames.Count) { throw 'No new UI frames. Open the specified app and interact during sampling.' }
$times = @($frames.Values.Ms | Sort-Object)
$late = @($frames.Values | Where-Object Missed).Count
[pscustomobject]@{
    Package = $Package
    Emulator = $emulated
    Seconds = [math]::Round($clock.Elapsed.TotalSeconds, 2)
    UiFrames = $frames.Count
    MissedDeadlines = $late
    MissedPercent = [math]::Round(100*$late/$frames.Count, 2)
    P50Ms = Get-Percentile 0.5
    P95Ms = Get-Percentile 0.95
    P99Ms = Get-Percentile 0.99
} | ConvertTo-Json
