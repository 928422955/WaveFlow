param(
    [switch]$Initialize,
    [switch]$ConfigureGitHub
)

$ErrorActionPreference = 'Stop'
$repo = '928422955/WaveFlow'
$secretName = 'ANDROID_PREVIEW_SIGNING'
$root = Split-Path $PSScriptRoot -Parent
$keys = Join-Path $env:LOCALAPPDATA 'WaveFlow\android-preview'
$store = Join-Path $keys 'preview.p12'
$protected = Join-Path $keys 'password.dpapi'
$tools = Join-Path $env:ANDROID_HOME 'build-tools\36.0.0'
$apkDirectory = Join-Path $root 'app\build\outputs\apk\preview'
$metadata = Get-Content -Raw -Encoding UTF8 (Join-Path $apkDirectory 'output-metadata.json') | ConvertFrom-Json
if ($metadata.applicationId -ne 'dev.waveflow.android.preview' -or $metadata.variantName -ne 'preview' -or
    $metadata.elements.Count -ne 1 -or $metadata.elements[0].outputFile -ne 'app-preview-unsigned.apk') {
    throw 'Expected a single unsigned WaveFlow Preview APK.'
}
$code = [int]$metadata.elements[0].versionCode
$inputApk = Join-Path $apkDirectory 'app-preview-unsigned.apk'
$release = Join-Path $root 'app\build\outputs\signed'
$outputApk = Join-Path $release "WaveFlow-android-$code.apk"
[IO.Directory]::CreateDirectory($release) | Out-Null
if ($ConfigureGitHub) {
    $remote = git -C $root remote get-url origin
    if ($LASTEXITCODE -ne 0 -or $remote -notin @("https://github.com/$repo", "https://github.com/$repo.git")) {
        throw 'Unexpected origin.'
    }
    $names = gh secret list --repo $repo --json name --jq '.[].name'
    if ($LASTEXITCODE -ne 0 -or $names -contains $secretName) {
        throw 'Cannot confirm an empty signing slot. Existing secrets will not be replaced.'
    }
}
try {
    if ($Initialize) {
        if ((Test-Path -LiteralPath $store) -or (Test-Path -LiteralPath $protected)) {
            throw 'Preview signing identity already exists.'
        }
        [IO.Directory]::CreateDirectory($keys) | Out-Null
        $random = [Security.Cryptography.RandomNumberGenerator]::Create()
        try {
            $bytes = New-Object byte[] 36
            $random.GetBytes($bytes)
            $env:WAVEFLOW_PREVIEW_PASS = [Convert]::ToBase64String($bytes)
        } finally {
            $random.Dispose()
        }
        $encrypted = ConvertTo-SecureString $env:WAVEFLOW_PREVIEW_PASS -AsPlainText -Force | ConvertFrom-SecureString
        [IO.File]::WriteAllText($protected, $encrypted)
        & "$env:JAVA_HOME\bin\keytool.exe" -genkeypair -keystore $store -storetype PKCS12 -alias waveflow-preview `
            -keyalg RSA -keysize 3072 -validity 10000 -dname 'CN=WaveFlow Android Preview' `
            -storepass:env WAVEFLOW_PREVIEW_PASS -keypass:env WAVEFLOW_PREVIEW_PASS -noprompt
        if ($LASTEXITCODE -ne 0) {
            throw 'Could not initialize preview signing.'
        }
    } else {
        $password = ConvertTo-SecureString ([IO.File]::ReadAllText($protected))
        $env:WAVEFLOW_PREVIEW_PASS = [Net.NetworkCredential]::new('', $password).Password
    }
    & "$tools\apksigner.bat" sign --ks $store --ks-key-alias waveflow-preview --ks-pass env:WAVEFLOW_PREVIEW_PASS `
        --out $outputApk $inputApk
    if ($LASTEXITCODE -ne 0) {
        throw 'Signing failed.'
    }
    & "$tools\apksigner.bat" verify $outputApk
    if ($LASTEXITCODE -ne 0) {
        throw 'APK verification failed.'
    }
    & "$tools\zipalign.exe" -c -P 16 4 $outputApk
    if ($LASTEXITCODE -ne 0) {
        throw 'APK alignment failed.'
    }
    if ($ConfigureGitHub) {
        $payload = @{
            store = [Convert]::ToBase64String([IO.File]::ReadAllBytes($store))
            password = $env:WAVEFLOW_PREVIEW_PASS
        } | ConvertTo-Json -Compress
        $payload | gh secret set $secretName --repo $repo
        if ($LASTEXITCODE -ne 0) {
            throw 'Could not register the preview signing secret.'
        }
    }
    Write-Output $outputApk
} finally {
    Remove-Item Env:WAVEFLOW_PREVIEW_PASS -ErrorAction SilentlyContinue
    Remove-Variable payload,password,encrypted,bytes -ErrorAction SilentlyContinue
}
