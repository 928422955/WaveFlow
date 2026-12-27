$ErrorActionPreference = 'Stop'
$root = Join-Path $PSScriptRoot '..\.local'
$archive = Join-Path $root 'mpv.7z'
$dll = Join-Path $root 'libmpv-2.dll'
$dllHash = '0CDEA144D82472C0FA7B74E6184D30CBEA123D2BCAD9F4F8DEC9BDED4FCCB62A'
$archiveHash = '9F7CB0C52E4E1297AA5AB2E33FE59273B81646A8D93B9361042D8D4C875D3AF5'
$url = 'https://github.com/shinchiro/mpv-winbuild-cmake/releases/download/20261210/mpv-dev-x86_64-20261210-git-afd386480c.7z'

if ((Test-Path -LiteralPath $dll) -and (Get-FileHash -LiteralPath $dll).Hash -eq $dllHash) {
    exit 0
}
New-Item -ItemType Directory -Path $root -Force | Out-Null
if (!(Test-Path -LiteralPath $archive) -or (Get-FileHash -LiteralPath $archive).Hash -ne $archiveHash) {
    curl.exe --fail --location --silent --show-error --retry 2 --output $archive $url
    if ($LASTEXITCODE -ne 0) {
        throw 'Unable to download libmpv'
    }
}
if ((Get-FileHash -LiteralPath $archive).Hash -ne $archiveHash) {
    throw 'libmpv archive: SHA-256 mismatch'
}
tar.exe -xf $archive -C $root libmpv-2.dll
if ($LASTEXITCODE -ne 0 -or (Get-FileHash -LiteralPath $dll).Hash -ne $dllHash) {
    throw 'libmpv library verification failed'
}
