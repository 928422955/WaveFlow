param(
    [switch]$Once,
    [switch]$Smoke,
    [string]$AndroidRoot = 'E:\Android',
    [switch]$Status,
    [switch]$Stop,
    [ValidateSet('emulator-5572', 'emulator-5574')]
    [string]$Device = 'emulator-5572'
)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$repoRoot = [IO.Path]::GetFullPath((Join-Path $root '..\..'))
$shared = Join-Path $root '..\..\crates\waveflow-core'
$AndroidRoot = (Resolve-Path -LiteralPath $AndroidRoot).Path
$output = Join-Path $AndroidRoot 'WaveFlow\debug'
$workspace = Join-Path $output 'workspace\apps\android'
$sourceFolders = @('app\src','core\offline\src','native\src','gradle')
$sharedFolders = @('..\..\crates\waveflow-core\src\sources','..\..\crates\waveflow-core\src\fnos')
$state = Join-Path $output 'local-check'
$expected = if ($Device -eq 'emulator-5574') { 'WaveFlow_Series_37' } else { 'WaveFlow_API37' }
$package = 'dev.waveflow.android.debug'
$statusPath = Join-Path $state 'status.json'
$stopPath = Join-Path $state 'stop'
$failurePath = Join-Path $state 'failure.txt'
$watchers = @()
$round = 0

<# 单个状态文件供本机查询，不保留正常构建日志和影片信息。 #>
function Set-Phase([string]$Phase) {
    $script:phase = $Phase
    $value = [ordered]@{ pid = $PID; phase = $Phase; device = $device; round = $round; time = (Get-Date -Format s) }
    [IO.File]::WriteAllText($statusPath, ($value | ConvertTo-Json -Compress))
}

<# 只监听源文件与构建定义，排除 Gradle 输出、Rust target 和模拟器文件。 #>
function Add-Watch([string]$Directory, [string]$Filter, [bool]$Recursive = $false) {
    $watch = [IO.FileSystemWatcher]::new($Directory, $Filter)
    $watch.IncludeSubdirectories = $Recursive
    $script:watchers += $watch
    foreach ($kind in 'Created','Changed','Deleted','Renamed','Error') {
        $id = "WaveFlow.$($watchers.Count).$kind"
        Register-ObjectEvent -InputObject $watch -EventName $kind -SourceIdentifier $id | Out-Null
    }
    $watch.EnableRaisingEvents = $true
}

<# 只在命令失败时返回有限的错误信息，不让原生命令的标准错误误判正常构建。 #>
function Invoke-Checked([string]$Command, [string[]]$Arguments) {
    $ErrorActionPreference = 'Continue'
    $result = & $Command @Arguments 2>&1
    if ($LASTEXITCODE -ne 0) {
        $errors = $result | Where-Object { "$_" -match '^\s*(e: |error|FAILURE|adb: |Execution failed|> (?!Task )|Caused by:|Suppressed:)' } | Select-Object -First 12
        if (!$errors) { $errors = $result | Select-Object -Last 10 }
        throw "$Command failed: $($errors -join [Environment]::NewLine)"
    }
    if ($Once) {
        $result | Select-String -Pattern '^BUILD SUCCESSFUL|^TotalTime:|^Status:|^Success$' | ForEach-Object { Write-Host $_.Line }
    }
}

<# 在任何安装或网络操作之前核对专用模拟器身份，不启动或切换其他设备。 #>
function Assert-Device {
    $name = adb -s $device emu avd name | Select-Object -First 1
    if (!$name -or $name.Trim() -ne $expected -or
        (adb -s $device shell getprop ro.kernel.qemu) -ne '1' -or
        (adb -s $device shell getprop ro.build.version.sdk) -ne '37' -or
        (adb -s $device shell getprop ro.product.cpu.abi) -ne 'x86_64' -or
        (adb -s $device shell getprop sys.boot_completed) -ne '1') {
        throw 'The dedicated WaveFlow Android 17 emulator is not available.'
    }
}

<# 仅在指定的 Android 17 模拟器上执行本地交互回归，不改变网络或登录状态。 #>
function Invoke-Smoke {
    Assert-Device
    Invoke-Checked 'adb' @('-s',$device,'shell','am','force-stop',$package)
    Invoke-Checked 'adb' @('-s',$device,'shell','settings','put','system','accelerometer_rotation','0')
    Invoke-Checked 'adb' @('-s',$device,'shell','settings','put','system','user_rotation','0')
    Invoke-Checked 'adb' @('-s',$device,'shell','test','-s','/sdcard/Download/WaveFlow-fixture.mp4')
    Invoke-Checked 'adb' @('-s',$device,'shell','test','-s','/sdcard/Download/WaveFlow-Letterbox.mkv')
    $suite = @(
        'LibraryPlaybackTest','HomeCacheTest','CollectionTest','SubtitleSearchTest','PlaybackBatchTest',
        'LibraryStateTest#offlineActions','LibraryStateTest#headerFollowsScroll','LibraryStateTest#playbackDirectory',
        'LibraryStateTest#gestureSettings','LibraryStateTest#playbackQuality','PlaybackSessionTest',
        'MobileInteractionTest#movieOverviewAndToolbar',
        'MobileInteractionTest#trackSelectionKeepsColumnsAligned',
        'MobileInteractionTest#downloadsOpenFromProfileAndStorage'
    ) | ForEach-Object { "dev.waveflow.android.$_" }
    $report = adb -s $device shell am instrument -w -e isolated true -e fixture true -e class ($suite -join ',') "$package.test/androidx.test.runner.AndroidJUnitRunner"
    if ($LASTEXITCODE -or !($report -match '^OK \(43 tests\)')) {
        $summary = $report | Where-Object { $_ -match 'Error in |Exception|AssertionError|Tests run:|INSTRUMENTATION_|at dev\.waveflow' } | Select-Object -First 12
        throw "Android 17: $($summary -join [Environment]::NewLine)"
    }
    Write-Host 'Android 17: OK (43 tests)'
}

<# 让 Kotlin 源码和生成代码同盘，仅同步构建输入，删除仅限副本中的过期源码。 #>
function Sync-BuildInputs {
    $files = @('build.gradle.kts','settings.gradle.kts','gradle.properties','gradlew.bat',
        'app\build.gradle.kts','app\proguard-rules.pro','core\offline\build.gradle.kts',
        'native\Cargo.toml','native\Cargo.lock','..\..\crates\waveflow-core\src\sources.rs')
    foreach ($folder in $sharedFolders) {
        $files += Get-ChildItem -LiteralPath "$root\$folder" -Recurse -File | ForEach-Object {
            '..\..\' + $_.FullName.Substring($repoRoot.Length + 1)
        }
    }
    foreach ($folder in $sourceFolders) {
        $files += Get-ChildItem -LiteralPath "$root\$folder" -Recurse -File | ForEach-Object {
            $_.FullName.Substring($root.Length + 1)
        }
        if (Test-Path -LiteralPath "$workspace\$folder") {
            foreach ($copy in Get-ChildItem -LiteralPath "$workspace\$folder" -Recurse -File) {
                $relative = $copy.FullName.Substring($workspace.Length + 1)
                if (![IO.File]::Exists("$root\$relative")) {
                    Remove-Item -LiteralPath $copy.FullName
                }
            }
        }
    }
    foreach ($file in $files) {
        $source = [IO.FileInfo]::new("$root\$file")
        $target = [IO.FileInfo]::new("$workspace\$file")
        if (!$target.Exists -or $target.LastWriteTimeUtc -ne $source.LastWriteTimeUtc -or $target.Length -ne $source.Length) {
            $target.Directory.Create()
            $source.CopyTo($target.FullName, $true) | Out-Null
        }
    }
}

<# 日常只做模拟器增量编译，测试包按需构建，不安装未变化的产物。 #>
function Invoke-Check {
    $script:round++
    Set-Phase 'building'
    Assert-Device
    Sync-BuildInputs
    $tasks = @(':app:assembleDebug')
    $apks = @('debug/app-debug.apk')
    if ($Smoke) {
        $tasks += ':app:assembleDebugAndroidTest'
        $apks += 'androidTest/debug/app-debug-androidTest.apk'
    }
    $tasks += @('--offline','--console=plain','--max-workers=5','--build-cache','--stacktrace',
        '-Pkotlin.compiler.execution.strategy=in-process','-PemulatorOnly=true')
    Invoke-Checked '.\gradlew.bat' $tasks
    if (Test-Path -LiteralPath $stopPath) {
        return
    }
    Set-Phase 'installing'
    Assert-Device
    $changed = $false
    foreach ($apk in $apks) {
        $path = Join-Path $workspace "app\build\outputs\apk\$apk"
        $stamp = (Get-Item -LiteralPath $path).LastWriteTimeUtc.Ticks
        if ($installed[$apk] -ne $stamp) {
            Invoke-Checked 'adb' @('-s',$device,'install','-r','-t',$path)
            $installed[$apk] = $stamp
            $changed = $true
        }
    }
    if ($Smoke) {
        Set-Phase 'testing'
        Invoke-Smoke
    }
    if ($changed -or $Smoke) {
        Invoke-Checked 'adb' @('-s',$device,'shell','am','start','-W','-n',"$package/dev.waveflow.android.MainActivity")
    }
    if (Test-Path -LiteralPath $failurePath) {
        Remove-Item -LiteralPath $failurePath
    }
    Set-Phase 'watching'
}

if ($Status -or $Stop) {
    if (!(Test-Path -LiteralPath $statusPath)) {
        return 'stopped'
    }
    $current = Get-Content -LiteralPath $statusPath -Raw | ConvertFrom-Json
    if ($current.phase -eq 'stopped' -or !(Get-Process -Id $current.pid -ErrorAction SilentlyContinue)) {
        return 'stopped'
    }
    if ($Stop) {
        [IO.File]::WriteAllText($stopPath, 'stop')
        return
    }
    return $current
}

$installed = @{}
$previous = @{}
$environment = @{
    ANDROID_HOME = "$AndroidRoot\Sdk"
    ANDROID_USER_HOME = "$AndroidRoot\User"
    ANDROID_AVD_HOME = "$AndroidRoot\Avd"
    ANDROID_NDK_HOME = "$AndroidRoot\Sdk\ndk\28.2.13676358"
    GRADLE_USER_HOME = "$AndroidRoot\Gradle"
    CARGO_TARGET_DIR = "$output\cargo"
    CARGO_NET_OFFLINE = 'true'
    TEMP = "$output\tmp"
    TMP = "$output\tmp"
    Path = "$AndroidRoot\Sdk\platform-tools;$AndroidRoot\NativeBuild\bin;$env:Path"
}
$created = $false
$mutex = [Threading.Mutex]::new($true, 'Local\WaveFlowAndroid17Checks', [ref]$created)
if (!$created) {
    $mutex.Dispose()
    throw 'WaveFlow Android checks are already running.'
}
Push-Location
try {
    [IO.Directory]::CreateDirectory($state) | Out-Null
    [IO.Directory]::CreateDirectory($workspace) | Out-Null
    Set-Location -LiteralPath $workspace
    [IO.Directory]::CreateDirectory($environment.TEMP) | Out-Null
    foreach ($name in $environment.Keys) {
        $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
        [Environment]::SetEnvironmentVariable($name, $environment[$name], 'Process')
    }
    if (Test-Path -LiteralPath $stopPath) {
        Remove-Item -LiteralPath $stopPath
    }
    if ($Once) {
        Invoke-Check
        return
    }
    foreach ($folder in $sourceFolders) {
        Add-Watch (Join-Path $root $folder) '*' $true
    }
    foreach ($folder in $root,"$root\app","$root\core\offline") {
        Add-Watch $folder '*.gradle.kts'
    }
    Add-Watch $root 'gradle.properties'
    Add-Watch $root 'gradlew.bat'
    Add-Watch "$root\app" 'proguard-rules.pro'
    Add-Watch "$root\native" 'Cargo.*'
    Add-Watch "$shared\src" 'sources.rs'
    Add-Watch (Join-Path $shared 'src\sources') '*' $true
    Add-Watch (Join-Path $shared 'src\fnos') '*' $true
    Add-Watch $PSScriptRoot 'check-*.ps1'
    Add-Watch $state 'stop'
    while (!(Test-Path -LiteralPath $stopPath)) {
        try {
            Invoke-Check
        } catch {
            [IO.File]::WriteAllText($failurePath, "$phase : $($_.Exception.Message)")
            Set-Phase 'failed'
        }
        if (Test-Path -LiteralPath $stopPath) {
            break
        }
        Wait-Event | Out-Null
        do {
            Get-Event | Where-Object { $_.SourceIdentifier -like 'WaveFlow.*' } | Remove-Event
            Start-Sleep -Milliseconds 500
        } while (Get-Event | Where-Object { $_.SourceIdentifier -like 'WaveFlow.*' })
    }
} finally {
    Get-EventSubscriber | Where-Object { $_.SourceIdentifier -like 'WaveFlow.*' } | Unregister-Event
    foreach ($watch in $watchers) {
        $watch.Dispose()
    }
    foreach ($name in $previous.Keys) {
        [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process')
    }
    Set-Phase 'stopped'
    Pop-Location
    $mutex.ReleaseMutex()
    $mutex.Dispose()
}
