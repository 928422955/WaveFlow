param(
    [ValidateSet('Series', 'Movie', 'Both')][string]$Section = 'Both',
    [string]$AndroidRoot = 'E:\Android',
    [switch]$Install,
    [switch]$Trace,
    [switch]$Enforce
)

$ErrorActionPreference = 'Stop'
$bridge = Join-Path $AndroidRoot 'Sdk\platform-tools\adb.exe'
$device = 'emulator-5574'
$package = 'dev.waveflow.android.benchmark'
$directory = Join-Path $AndroidRoot 'WaveFlow\debug'
if ((& $bridge -s $device emu avd name | Select-Object -First 1).Trim() -ne 'WaveFlow_Series_37' -or
    (& $bridge -s $device shell getprop ro.kernel.qemu) -ne '1' -or
    (& $bridge -s $device shell getprop ro.build.version.sdk) -ne '37') {
    throw 'The dedicated Android 17 emulator is not ready.'
}
if ($Install) {
    $outputs = Join-Path $directory 'workspace\apps\android\app\build\outputs\apk'
    foreach ($apk in 'benchmark\app-benchmark.apk', 'androidTest\benchmark\app-benchmark-androidTest.apk') {
        & $bridge -s $device install -r -t (Join-Path $outputs $apk)
        if ($LASTEXITCODE) { throw 'Benchmark installation failed.' }
    }
}
$sections = if ($Section -eq 'Both') { 'Series', 'Movie' } else { $Section }
$failed = $false
foreach ($page in $sections) {
    if ($Trace) {
        [IO.Directory]::CreateDirectory((Join-Path $directory "tmp")) | Out-Null
        $name = "waveflow-$page-$([guid]::NewGuid().ToString('N')).perfetto-trace"
        $remote = "/data/misc/perfetto-traces/$name"
        $local = Join-Path $directory "tmp\$name"
        & $bridge -s $device shell "perfetto -D -o $remote -t 18s -b 32mb -a $package sched gfx view dalvik 2>&1"
        if ($LASTEXITCODE) { throw 'Perfetto could not start.' }
        $clock = [Diagnostics.Stopwatch]::StartNew()
    }
    $launch = Start-Job -ArgumentList $bridge,$device,$package -ScriptBlock {
        param($adb,$serial,$app)
        Start-Sleep -Milliseconds 1800
        & $adb -s $serial shell am start -W -n "$app/dev.waveflow.android.MainActivity"
    }
    try {
        $report = & $bridge -s $device shell am instrument -w -r -e detailFixture $page -e class 'dev.waveflow.android.SeriesFrameTest#isolatedDetailFrames' "$package.test/androidx.test.runner.AndroidJUnitRunner"
        $samples = @($report | Where-Object { $_ -match "^INSTRUMENTATION_STATUS: stream=$page round=" })
        if ($LASTEXITCODE -or $samples.Count -ne 3 -or !($report -match '^OK \(1 test\)')) {
            throw "$page frame collection failed or incomplete."
        }
        foreach ($sample in $samples) {
            if ($sample -notmatch 'missed=(\d+)/([1-9]\d*) lost=0 ') { throw 'Invalid sample.' }
            if (100 * [int]$Matches[1] -ge 5 * [int]$Matches[2]) { $failed = $true }
            Write-Output $sample.Substring($sample.IndexOf('=') + 1)
        }
    } finally {
        Receive-Job $launch -Wait -AutoRemoveJob | Out-Null
        if ($Trace) {
            Start-Sleep -Milliseconds ([math]::Max(0, 19200 - [int]$clock.ElapsedMilliseconds))
            & $bridge -s $device pull $remote $local
            if ($LASTEXITCODE -or !(Get-Item -LiteralPath $local).Length) { throw 'Missing trace.' }
            & $bridge -s $device shell rm $remote
            Write-Output $local
        }
    }
}
if ($Enforce -and $failed) { throw 'Frame deadline target missed.' }
