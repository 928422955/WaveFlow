param(
    [Parameter(Mandatory)]
    [ValidatePattern('^emulator-[0-9]+$')]
    [string]$Device,
    [switch]$Downloaded
)

$ErrorActionPreference = 'Stop'
$package = 'dev.waveflow.android.debug'
$component = "$package/dev.waveflow.android.MainActivity"
$fixture = 'WaveFlow-fixture.mp4'

<# 只对指定模拟器发出命令，失败时立即中止。 #>
function Invoke-Device {
    $result = & adb -s $Device shell @args
    if ($LASTEXITCODE -ne 0) {
        throw "adb shell failed: $($args[0])"
    }
    return $result
}

<# 读取当前可见的语义节点，忽略系统动画期间尚未生成的窗口。 #>
function Read-Screen {
    $dump = Invoke-Device uiautomator dump /sdcard/waveflow-regression.xml
    if ($dump -notmatch 'dumped') {
        return
    }
    [xml]$tree = (Invoke-Device cat /sdcard/waveflow-regression.xml) -join ''
    return $tree
}

<# 在控件实际可见范围内按相对位置点击，兼容不同屏幕尺寸。 #>
function Press-Control([xml]$Tree, [string]$Selector, [double]$Fraction = 0.5) {
    $control = $Tree.SelectSingleNode($Selector)
    if (!$control -or $control.bounds -notmatch '^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$') {
        throw "Control not available: $Selector"
    }
    $horizontal = [int]$Matches[1] + [int](([int]$Matches[3] - [int]$Matches[1]) * $Fraction)
    $vertical = [int](([int]$Matches[2] + [int]$Matches[4]) / 2)
    Invoke-Device input tap $horizontal $vertical
}

<# 等待一分钟本地样片进入指定时间范围，避免把播放器按钮当作播放成功。 #>
function Wait-Position([int]$Min, [int]$Max) {
    for ($attempt = 0; $attempt -lt 4; $attempt++) {
        $tree = Read-Screen
        if (!$tree) {
            continue
        }
        $clock = $tree.SelectSingleNode('//node[contains(@text, " / 01:00")]')
        $overlay = '//node[@content-desc="Show or hide controls"]'
        if (!$clock -and $tree.SelectSingleNode($overlay)) {
            Press-Control $tree $overlay 0.15
            continue
        }
        if ($clock -and $clock.text -match '^00:(\d\d) / 01:00$') {
            $second = [int]$Matches[1]
            if ($second -ge $Min -and $second -le $Max) {
                return $tree
            }
        }
    }
    throw "Playback position outside expected range $Min..$Max"
}

<# 按文件名定位首页的续播卡，避免误点同名海报或其他影片。 #>
function Start-Fixture {
    Invoke-Device am force-stop $package
    Invoke-Device am start -W -n $component | Out-Null
    $tree = Read-Screen
    $target = "//node[@resource-id='resume_card' and node[@text='$fixture']]"
    if (!$tree -or !$tree.SelectSingleNode($target)) {
        throw 'Pause the selected fixture partway through and leave its resume card visible.'
    }
    Press-Control $tree $target
}

<# 从资料库筛选已下载副本，避免误用系统选择器导入的同一段样片。 #>
function Start-Downloaded {
    Invoke-Device am force-stop $package
    Invoke-Device am start -W -n $component | Out-Null
    Press-Control (Read-Screen) '//node[@text="Library"]'
    Press-Control (Read-Screen) '//node[@text="Downloaded"]'
    $tree = Read-Screen
    $sample = $tree.SelectSingleNode('//node[starts-with(@text,"Offline sample ")]')
    if (!$sample -or $sample.text -notmatch '^Offline sample [0-9]+$') {
        throw 'Download the one-minute sample with the fixture instrumentation option first.'
    }
    $script:fixture = $sample.text
    Press-Control $tree "//node[@text='$fixture']"
    Press-Control (Read-Screen) '//node[@text="Play" or @text="Continue watching" or @text="Replay"]'
}

if ((Invoke-Device getprop ro.kernel.qemu) -ne '1' -or (Invoke-Device getprop ro.build.version.sdk) -ne '37') {
    throw 'Requires the dedicated Android 17 (API 37) emulator.'
}
if ((Invoke-Device settings get global airplane_mode_on) -ne '1' -or
    (Invoke-Device settings get global wifi_on) -ne '0') {
    throw 'Enable airplane mode and turn off Wi-Fi on the test emulator first.'
}
if ($Downloaded) {
    Start-Downloaded
} else {
    Start-Fixture
}
$playing = Wait-Position 0 59
Press-Control $playing '//node[@content-desc="Pause"]'
$paused = Wait-Position 0 59
Press-Control $paused '//node[@class="android.widget.SeekBar"]' 0.65
$later = Wait-Position 37 42
Press-Control $later '//node[@class="android.widget.SeekBar"]' 0.25
$earlier = Wait-Position 12 17
if (!$earlier.SelectSingleNode('//node[@content-desc="Play"]')) {
    throw 'Seeking unexpectedly resumed playback.'
}
Start-Fixture
$resumed = Wait-Position 12 23
$first = $resumed.SelectSingleNode('//node[contains(@text, " / 01:00")]').text
Start-Sleep -Seconds 2
$advanced = Wait-Position 15 31
$last = $advanced.SelectSingleNode('//node[contains(@text, " / 01:00")]').text
if ($first -ge $last) {
    throw 'Playback clock did not advance after restart.'
}
Invoke-Device input keyevent 4
