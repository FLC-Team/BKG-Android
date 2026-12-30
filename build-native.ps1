#Requires -Version 7.2
param(
    [string]$DesktopRoot,
    [string]$Ndk = $env:ANDROID_NDK_HOME,
    [string]$WindowsSdkRoot = $env:WindowsSdkDir,
    [switch]$HostOnly
)
$ErrorActionPreference = 'Stop'
# Rust needs a native Windows linker for the binding generator, even when targeting Android.
if (!$IsWindows -and !$IsLinux) { throw 'Native builds require Windows or Linux x64.' }
if ($IsWindows -and !(Get-Command cl.exe -ErrorAction SilentlyContinue)) {
    $locator = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio/Installer/vswhere.exe'
    $vs = & $locator -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    if (!$vs) { throw 'Install Visual Studio C++ x64 build tools or run from Developer PowerShell.' }
    & "$vs/Common7/Tools/Launch-VsDevShell.ps1" -Arch amd64 -HostArch amd64 -SkipAutomaticLocation
}
if ($IsWindows -and $WindowsSdkRoot) {
    $kit = (Resolve-Path $WindowsSdkRoot).Path
    $version = Get-ChildItem "$kit/Lib" -Directory | Where-Object {
        Test-Path "$($_.FullName)/um/x64/kernel32.lib"
    } | Sort-Object Name -Descending | Select-Object -ExpandProperty Name -First 1
    if (!$version) { throw 'Windows SDK x64 libraries missing' }
    $env:LIB += ";$kit\Lib\$version\um\x64;$kit\Lib\$version\ucrt\x64"
    $env:INCLUDE += ";$kit\Include\$version\um;$kit\Include\$version\shared;$kit\Include\$version\ucrt"
    $env:Path += ";$kit\bin\$version\x64"
}
if (!$env:CARGO_HOME) { $env:CARGO_HOME = Join-Path $PSScriptRoot '.agent/cargo' }
if (!$Ndk) {
    $sdk = $env:ANDROID_HOME
    if (!$sdk) { $sdk = Join-Path $HOME 'AppData/Local/Android/Sdk' }
    $Ndk = Join-Path $sdk 'ndk/27.2.12479018'
}
$hostTag = if ($IsWindows) { 'windows-x86_64' } else { 'linux-x86_64' }
$exe = if ($IsWindows) { '.exe' } else { '' }
$wrapper = if ($IsWindows) { '.cmd' } else { '' }
$hostLibrary = if ($IsWindows) { 'bk_core.dll' } else { 'libbk_core.so' }
$tools = Join-Path $Ndk "toolchains/llvm/prebuilt/$hostTag/bin"
$out = Join-Path $PSScriptRoot 'android/app/build/native'
$manifest = Join-Path $PSScriptRoot 'core/Cargo.toml'
$targetDir = Join-Path $PSScriptRoot 'core/target'
$oldAndroid = $env:BK_ANDROID_SALT
$oldTrack = $env:BK_TRACK_SALT
$oldParams = $env:BK_PARAMS_SALT
$oldWeb = $env:BK_WEB_SALT
$oldFm = $env:BK_FM_TAG
$oldCloud = $env:BK_CLOUD_SALT
$oldPublic = $env:BK_RSA_PUBLIC_DER
$oldKrc = $env:BK_KRC_TABLE

# Read only static protocol parameters. Never import desktop settings or execute JavaScript.
function Read-ProtocolConstant([string]$Source, [string]$Name) {
    $pattern = '(?s)const ' + $Name + ' = [^{]+\{[^{]*?const str = isLite \? [^:]+:\s*.(\w+).;'
    $match = [regex]::Match($Source, $pattern)
    if (!$match.Success) { throw "Unrecognized desktop protocol constant in $Name" }
    return $match.Groups[1].Value
}

function Invoke-CoreBuild {
    & cargo build --locked --manifest-path $manifest --target-dir $targetDir @args
    if ($LASTEXITCODE) { throw "Cargo build failed ($LASTEXITCODE)" }
}

try {
    if ($DesktopRoot) {
        $source = Get-Content (Join-Path $DesktopRoot 'KuGouMusicApi/util/helper.js') -Raw -Encoding UTF8
        $env:BK_ANDROID_SALT = Read-ProtocolConstant $source 'signatureAndroidParams'
        $env:BK_TRACK_SALT = Read-ProtocolConstant $source 'signKey'
        $env:BK_PARAMS_SALT = Read-ProtocolConstant $source 'signParamsKey'
        $env:BK_WEB_SALT = [regex]::Match($source, "const signatureWebParams[^\{]+\{\s*const str = '(\w+)'").Groups[1].Value
        $fm = Get-Content (Join-Path $DesktopRoot 'KuGouMusicApi/module/personal_fm.js') -Raw -Encoding UTF8
        $env:BK_FM_TAG = [regex]::Match($fm, "fakem:\s*'([\w-]+)'").Groups[1].Value
        $env:BK_CLOUD_SALT = [regex]::Match($source, "const signCloudKey[^\{]+\{\s*const str = '(\w+)'").Groups[1].Value
        $crypto = Get-Content (Join-Path $DesktopRoot 'KuGouMusicApi/util/crypto.js') -Raw -Encoding UTF8
        $public = [regex]::Match($crypto, 'const publicRasKey = .-----BEGIN PUBLIC KEY-----\\n(.+?)\\n-----END PUBLIC KEY-----')
        $env:BK_RSA_PUBLIC_DER = $public.Groups[1].Value.Replace('\n', '')
        # Share the desktop file format with the in-process reader, without loading Node or user data.
        $lyricCodec = Get-Content (Join-Path $DesktopRoot 'KuGouMusicApi/util/util.js') -Raw -Encoding UTF8
        $table = [regex]::Match($lyricCodec, '(?s)const decodeLyrics\s*=.*?const enKey\s*=\s*\[(\s*\d+(?:\s*,\s*\d+){15})\s*\]')
        if (!$table.Success) { throw 'Unsupported desktop KRC format' }
        $env:BK_KRC_TABLE = [Convert]::ToBase64String([byte[]]($table.Groups[1].Value -split ','))
        if (!$env:BK_WEB_SALT -or !$env:BK_FM_TAG -or !$env:BK_CLOUD_SALT -or !$env:BK_RSA_PUBLIC_DER) {
            throw 'Unsupported reference API format'
        }
    }
    if (!$env:BK_ANDROID_SALT -or !$env:BK_TRACK_SALT) {
        Write-Warning 'No desktop protocol configuration supplied. Local playback remains available.'
    }
    Invoke-CoreBuild --features cli --lib --bin uniffi-bindgen
    Push-Location (Join-Path $PSScriptRoot 'core')
    try {
        & "$targetDir/debug/uniffi-bindgen$exe" generate --library "$targetDir/debug/$hostLibrary" --config uniffi.toml --language kotlin --out-dir "$out/kotlin" --no-format
        if ($LASTEXITCODE) { throw 'Binding generation failed' }
    } finally { Pop-Location }
    if ($HostOnly) { return }

    foreach ($abi in @('arm64-v8a','x86_64')) {
        $target = if ($abi -eq 'arm64-v8a') { 'aarch64-linux-android' } else { 'x86_64-linux-android' }
        $key = $target.Replace('-','_').ToUpperInvariant()
        $cc = Join-Path $tools "$($target)26-clang$wrapper"
        if (!(Test-Path -LiteralPath $cc)) { throw "NDK compiler not found: $cc" }
        Set-Item "env:CC_$($key.ToLowerInvariant())" $cc
        Set-Item "env:AR_$($key.ToLowerInvariant())" "$tools/llvm-ar$exe"
        Set-Item "env:CARGO_TARGET_$($key)_LINKER" "$tools/clang$exe"
        Set-Item "env:CARGO_TARGET_$($key)_RUSTFLAGS" "-C link-arg=--target=$($target)26 -C link-arg=-Wl,-z,max-page-size=16384"
        Invoke-CoreBuild --target $target --release --lib
        $destination = Join-Path $out "jniLibs/$abi"
        New-Item -ItemType Directory -Path $destination -Force | Out-Null
        Copy-Item -LiteralPath "$targetDir/$target/release/libbk_core.so" -Destination $destination
    }
} finally {
    $env:BK_ANDROID_SALT = $oldAndroid
    $env:BK_TRACK_SALT = $oldTrack
    $env:BK_PARAMS_SALT = $oldParams
    $env:BK_WEB_SALT = $oldWeb
    $env:BK_FM_TAG = $oldFm
    $env:BK_CLOUD_SALT = $oldCloud
    $env:BK_RSA_PUBLIC_DER = $oldPublic
    $env:BK_KRC_TABLE = $oldKrc
}
