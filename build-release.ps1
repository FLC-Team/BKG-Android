#Requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^v\d+\.\d+\.\d+(-pre[1-9]\d*)?$')][string]$Tag,
    [Parameter(Mandatory)][string]$DesktopRoot,
    [string]$WindowsSdkRoot = $env:WindowsSdkDir,
    [switch]$Offline,
    [switch]$Unsigned
)
$ErrorActionPreference = 'Stop'
if (!$env:ANDROID_HOME) { throw 'Set ANDROID_HOME to the Android SDK directory.' }
$project = Join-Path $PSScriptRoot 'android'
$version = $Tag.Substring(1)
$config = Get-Content "$project/app/build.gradle.kts" -Raw
if ($config -cnotmatch '(?m)^\s*versionName = "([^"]+)"' -or $Matches[1] -cne $version) {
    throw "Tag $Tag does not match the application version."
}

# Require the desktop reference so a release cannot silently lose online support.
$reference = (Resolve-Path -LiteralPath $DesktopRoot).Path
$ndk = Join-Path $env:ANDROID_HOME 'ndk/27.2.12479018'
$wrapper = if ($IsWindows) { "$project/gradlew.bat" } else { "$project/gradlew" }
$flags = @('--no-daemon', '--console=plain', '-PbkSplitApks=true', '-PbkDevRelease=false')
$oldOffline = $env:CARGO_NET_OFFLINE
try {
    if ($Offline) {
        $env:CARGO_NET_OFFLINE = 'true'
        $flags += '--offline'
    }
    & "$PSScriptRoot/build-native.ps1" -DesktopRoot $reference -Ndk $ndk -WindowsSdkRoot $WindowsSdkRoot
    & $wrapper -p $project @flags :app:testReleaseUnitTest :app:lintRelease :app:assembleRelease
    if ($LASTEXITCODE) { throw "Release build failed ($LASTEXITCODE)" }
} finally { $env:CARGO_NET_OFFLINE = $oldOffline }

if (!$Unsigned) { & "$PSScriptRoot/sign-apks.ps1" -Tag $Tag }
