#Requires -Version 7.2
param(
    [Parameter(Mandatory)][ValidatePattern('^v\d+\.\d+\.\d+(-pre[1-9]\d*)?$')][string]$Tag,
    [string]$Keystore = "$PSScriptRoot/.agent/signing/betterkugou.p12"
)
$ErrorActionPreference = 'Stop'
$version = $Tag.Substring(1)
$source = "$PSScriptRoot/android/app/build/outputs/apk/release"
$output = "$PSScriptRoot/outputs/$Tag"
$tools = Join-Path $env:ANDROID_HOME 'build-tools/35.0.0'
$signer = if ($IsWindows) { "$tools/apksigner.bat" } else { "$tools/apksigner" }
$aapt = if ($IsWindows) { "$tools/aapt.exe" } else { "$tools/aapt" }
$certificate = '06826ba2775e99b929c0b55be51c26159c18a2ff7741fd4fae537ff6b117c57c'
$abis = @('arm64-v8a', 'x86_64')
$metadata = Get-Content -LiteralPath "$source/output-metadata.json" -Raw | ConvertFrom-Json
if ($metadata.variantName -ne 'release' -or $metadata.applicationId -ne 'cn.flc.betterkugou' -or
    $metadata.elements.Count -ne 3 -or @($metadata.elements.versionCode | Sort-Object -Unique).Count -ne 1) {
    throw 'Expected one release with two splits and a universal APK.'
}

# Inspect the actual package as well as Gradle's output list before using a signing key.
function Test-ReleasePackage([string]$Path, [string[]]$Expected) {
    $badging = & $aapt dump badging $Path
    $identity = "package: name='cn.flc.betterkugou' versionCode='$($metadata.elements[0].versionCode)' versionName='$version' "
    if ($LASTEXITCODE -or !$badging[0].StartsWith($identity) -or $badging -match '^application-debuggable') {
        throw "Invalid package, version or build type: $Path"
    }
    $archive = [IO.Compression.ZipFile]::OpenRead($Path)
    try {
        $actual = $archive.Entries.FullName -cmatch '^lib/[^/]+/[^/]+\.so$' |
            ForEach-Object { $_.Split('/')[1] } | Sort-Object -Unique
        if (($actual -join ',') -cne ($Expected -join ',')) { throw "Unexpected ABI set in $Path" }
        foreach ($abi in $Expected) {
            foreach ($lib in 'libbk_core.so', 'libjnidispatch.so') {
                if (!$archive.GetEntry("lib/$abi/$lib").Length) { throw "Missing $abi/$lib in $Path" }
            }
        }
    } finally { $archive.Dispose() }
}

$files = foreach ($name in ($abis + 'universal')) {
    $file = "app-$name-release-unsigned.apk"
    $element = @($metadata.elements | Where-Object outputFile -CEQ $file)
    if ($element.Count -ne 1 -or $element[0].versionName -cne $version) { throw "Missing $file for $Tag" }
    $expected = if ($name -eq 'universal') { $abis } else { $name }
    Test-ReleasePackage "$source/$file" $expected
    [pscustomobject]@{ Source = "$source/$file"; Name = "BetterKuGou-Android-$version-$name.apk" }
}

# Windows can unlock the local password via DPAPI. CI supplies it to just this step.
$useLocalPassword = !$env:BK_RELEASE_PASSWORD
if ($useLocalPassword) {
    if (!$IsWindows) { throw 'Set BK_RELEASE_PASSWORD before signing.' }
    $secure = Get-Content "$PSScriptRoot/.agent/signing/password.dpapi" -Raw | ConvertTo-SecureString
    $env:BK_RELEASE_PASSWORD = [Net.NetworkCredential]::new('', $secure).Password
}
try {
    $null = New-Item -ItemType Directory -Force -Path $output
    $checksums = foreach ($file in $files) {
        $dest = "$output/$($file.Name)"
        & $signer sign --ks $Keystore --ks-key-alias betterkugou --ks-pass env:BK_RELEASE_PASSWORD --v4-signing-enabled false --out $dest $file.Source | Out-Host
        if ($LASTEXITCODE) { throw "Signing failed for $dest" }
        $verification = & $signer verify --print-certs $dest
        if ($LASTEXITCODE -or $verification -notcontains "Signer #1 certificate SHA-256 digest: $certificate") {
            throw "Invalid signature or unexpected release certificate for $dest"
        }
        "$((Get-FileHash -Algorithm SHA256 -LiteralPath $dest).Hash.ToLowerInvariant())  $($file.Name)"
    }
    $checksums | Set-Content -Encoding ascii -LiteralPath "$output/SHA256SUMS.txt"
    $checksums
} finally {
    if ($useLocalPassword) { $env:BK_RELEASE_PASSWORD = $null }
}
