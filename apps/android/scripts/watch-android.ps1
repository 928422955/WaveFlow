param(
    [switch]$Status,
    [switch]$Stop
)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$shared = Join-Path $root '..\..\crates\waveflow-core'
$state = Join-Path $root '.gradle\local-check'
$device = 'emulator-5572'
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
        throw "$Command failed: $(($result | Select-Object -Last 12) -join [Environment]::NewLine)"
    }
}

<# 在任何安装或网络操作之前核对专用模拟器身份，不启动或切换其他设备。 #>
function Assert-Device {
    $name = adb -s $device emu avd name | Select-Object -First 1
    if (!$name -or $name.Trim() -ne 'WaveFlow_API37' -or
        (adb -s $device shell getprop ro.kernel.qemu) -ne '1' -or
        (adb -s $device shell getprop ro.build.version.sdk) -ne '37') {
        throw 'The dedicated WaveFlow Android 17 emulator is not available.'
    }
}

<# 先做静态和单元检查；任何环节出错都不继续安装，等待下一次修改再重试。 #>
function Invoke-Check {
    $script:round++
    Set-Phase 'building'
    Invoke-Checked 'cargo' @('test','--manifest-path','native/Cargo.toml','--locked','--lib')
    Invoke-Checked '.\gradlew.bat' @(':core:offline:build',':app:lintDebug',':app:assembleDebug',
        ':app:assembleDebugAndroidTest','--console=plain','--max-workers=6')
    if (Test-Path -LiteralPath $stopPath) {
        return
    }
    Set-Phase 'installing'
    Assert-Device
    foreach ($apk in 'debug/app-debug.apk','androidTest/debug/app-debug-androidTest.apk') {
        Invoke-Checked 'adb' @('-s',$device,'install','-r',"app/build/outputs/apk/$apk")
    }
    Set-Phase 'testing'
    & "$PSScriptRoot\check-journey.ps1" -Device $device
    Invoke-Checked 'adb' @('-s',$device,'shell','am','start','-W','-n',"$package/dev.waveflow.android.MainActivity")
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
    if (!(Get-Process -Id $current.pid -ErrorAction SilentlyContinue)) {
        return 'stopped'
    }
    if ($Stop) {
        [IO.File]::WriteAllText($stopPath, 'stop')
        return
    }
    return $current
}

$created = $false
$mutex = [Threading.Mutex]::new($true, 'Local\WaveFlowAndroid17Checks', [ref]$created)
if (!$created) {
    $mutex.Dispose()
    throw 'WaveFlow Android checks are already running.'
}
Push-Location $root
try {
    [IO.Directory]::CreateDirectory($state) | Out-Null
    if (Test-Path -LiteralPath $stopPath) {
        Remove-Item -LiteralPath $stopPath
    }
    foreach ($folder in 'app\src','core\offline\src','native\src','gradle') {
        Add-Watch (Join-Path $root $folder) '*' $true
    }
    foreach ($folder in $root,"$root\app","$root\core\offline") {
        Add-Watch $folder '*.gradle.kts'
    }
    Add-Watch $root 'gradle.properties'
    Add-Watch "$root\native" 'Cargo.*'
    Add-Watch "$shared\src" 'sources.rs'
    Add-Watch $PSScriptRoot 'check-*.ps1'
    Add-Watch $state 'stop'
    while (!(Test-Path -LiteralPath $stopPath)) {
        try {
            Invoke-Check
        } catch {
            [IO.File]::WriteAllText($failurePath, "$phase : $($_.Exception.Message.Split([char]10)[0])")
            Set-Phase 'failed'
        }
        if (Test-Path -LiteralPath $stopPath) {
            break
        }
        Wait-Event | Out-Null
        do {
            Get-Event | Where-Object { $_.SourceIdentifier -like 'WaveFlow.*' } | Remove-Event
            Start-Sleep -Seconds 3
        } while (Get-Event | Where-Object { $_.SourceIdentifier -like 'WaveFlow.*' })
    }
} finally {
    Get-EventSubscriber | Where-Object { $_.SourceIdentifier -like 'WaveFlow.*' } | Unregister-Event
    foreach ($watch in $watchers) {
        $watch.Dispose()
    }
    Set-Phase 'stopped'
    Pop-Location
    $mutex.ReleaseMutex()
    $mutex.Dispose()
}
