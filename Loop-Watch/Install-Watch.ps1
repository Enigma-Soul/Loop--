#requires -Version 7.0
param(
    [string]$Apk = "$PSScriptRoot/app/build/outputs/apk/debug/app-debug.apk",
    [string]$Endpoint = 'https://enigmasoul.dpdns.org',
    [string]$Credentials,
    [string]$Serial,
    [string]$Adb = 'adb'
)
$ErrorActionPreference = 'Stop'
$package = 'org.loopremote.watch'
$device = @()
if ($Serial) { $device = @('-s', $Serial) }
if ($Endpoint -cne 'https://enigmasoul.dpdns.org') {
    throw 'Refusing to send stored credentials to another origin.'
}
$token = if ($Credentials) {
    (Get-Content -LiteralPath $Credentials -Raw | ConvertFrom-Json).watch.token
} else {
    Read-Host 'Watch token' -MaskInput
}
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
