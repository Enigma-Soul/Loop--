#requires -Version 7.0
param(
    [string]$Apk = "$PSScriptRoot/app/build/outputs/apk/debug/app-debug.apk",
    [string]$Credentials,
    [string]$Serial,
    [string]$Adb = 'adb'
)
$ErrorActionPreference = 'Stop'
$package = 'org.loopremote.watch'
$device = @()
if ($Serial) { $device = @('-s', $Serial) }
function Get-WatchSetting([string]$Name) {
    $value = [Environment]::GetEnvironmentVariable($Name)
    if ($value) { return $value }
    return [Environment]::GetEnvironmentVariable($Name, 'User')
}
$Endpoint = Get-WatchSetting 'LOOP_WATCH_ENDPOINT'
if ($Endpoint -cnotmatch '^https://[^/?#@\s\\]+/?$' -or
    ![Uri]::IsWellFormedUriString($Endpoint, [UriKind]::Absolute)) {
    throw 'Set LOOP_WATCH_ENDPOINT to a trusted HTTPS origin before installing.'
}
if (!$PSBoundParameters.ContainsKey('Apk') -and $PSCommandPath -match 'Install-Watch-([0-9a-f]{7,40})\.ps1$') {
    $Apk = Join-Path $PSScriptRoot "Loop-Watch-$($Matches[1]).apk"
}
if (!(Test-Path -LiteralPath $Apk -PathType Leaf)) { throw 'Watch APK not found' }
$token = if ($Credentials) {
    (Get-Content -LiteralPath $Credentials -Raw | ConvertFrom-Json).watch.token
} else {
    Get-WatchSetting 'LOOP_WATCH_TOKEN'
}
if (!$Credentials -and !$token) { $token = Read-Host 'Watch token' -MaskInput }
if ($token -cnotmatch '^[A-Za-z0-9_-]{32,256}$') { throw 'Invalid watch token' }
$config = @{endpoint = $Endpoint; simulator = $token} | ConvertTo-Json -Compress

function Invoke-WatchAdb {
    & $Adb @device @args
    if ($LASTEXITCODE) { throw "ADB failed ($LASTEXITCODE)" }
}

Invoke-WatchAdb install -r $Apk
Invoke-WatchAdb shell am force-stop $package
Invoke-WatchAdb shell run-as $package mkdir -p files
Invoke-WatchAdb shell run-as $package rm -f files/setup.ok
# 仅通过标准输入传递凭证，不放入命令行或共享目录。
try {
    $config | & $Adb @device shell -T "run-as $package sh -c 'umask 077; cat > files/setup.json'"
    if ($LASTEXITCODE) { throw 'Could not stage watch configuration' }
    Invoke-WatchAdb shell am start -W -n "$package/.MainActivity"
    Invoke-WatchAdb shell run-as $package test -f files/setup.ok
} finally {
    Invoke-WatchAdb shell run-as $package rm -f files/setup.json files/setup.ok
}
