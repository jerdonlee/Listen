param([switch]$Offline, [switch]$Release)

$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot

$listenSdk = $env:ANDROID_HOME
if (!$listenSdk) { $listenSdk = $env:ANDROID_SDK_ROOT }
if (!$listenSdk) { $listenSdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
$env:ANDROID_HOME = $listenSdk

$listenVariant = if ($Release) { 'Release' } else { 'Debug' }
$listenGradleArgs = @("assemble$listenVariant", "lint$listenVariant")
if ($Offline) { $listenGradleArgs += '--offline' }
& .\gradlew.bat @listenGradleArgs
if ($LASTEXITCODE -ne 0) { throw 'Listen build or lint failed.' }

$listenTools = Join-Path $listenSdk 'build-tools\36.0.0'
$listenBuiltApk = if ($Release) {
    Join-Path $PSScriptRoot 'app\build\outputs\apk\release\app-release-unsigned.apk'
} else {
    Join-Path $PSScriptRoot 'app\build\outputs\apk\debug\app-debug.apk'
}
$listenBadging = & (Join-Path $listenTools 'aapt.exe') dump badging $listenBuiltApk
if ($LASTEXITCODE -ne 0 -or $listenBadging[0] -notmatch "name='com\.noirfolk\.listen' versionCode='([0-9]+)' versionName='([0-9]{1,5}\.[0-9]{1,5}\.[0-9]{1,5})'") {
    throw 'Could not verify the APK version.'
}
$listenVersionCode = [int]$Matches[1]
$listenVersion = $Matches[2]
$listenBaseName = "Listen-$listenVersion-$listenVariant-Android"
$listenOutput = Join-Path $PSScriptRoot "Application\$listenBaseName"
if (Test-Path -LiteralPath $listenOutput) {
    $listenOutput = "$listenOutput-$(Get-Date -Format 'yyyyMMdd-HHmmss')"
    if (Test-Path -LiteralPath $listenOutput) { throw "Output folder already exists: $listenOutput" }
}

New-Item -ItemType Directory -Path $listenOutput -Force | Out-Null
$listenSigner = Join-Path $listenTools 'apksigner.bat'
if ($Release) {
    $listenKeys = if ($env:LISTEN_SIGNING_DIRECTORY) { $env:LISTEN_SIGNING_DIRECTORY } else {
        Join-Path $env:LOCALAPPDATA 'Noirfolk\ListenSigning'
    }
    $listenScope = [Security.Cryptography.DataProtectionScope]::CurrentUser
    $listenApk = Join-Path $listenOutput 'Listen.apk'
    $listenKeystore = Join-Path $listenKeys 'listen-android.p12'
    $listenLineage = Join-Path $listenKeys 'android-lineage.bin'
    $listenPassword = [Security.Cryptography.ProtectedData]::Unprotect(
        [IO.File]::ReadAllBytes((Join-Path $listenKeys 'android-password.dpapi')), $null, $listenScope)
    try {
        $env:LISTEN_APK_STORE_PASSWORD = [Text.Encoding]::UTF8.GetString($listenPassword)
        $listenSigningArgs = @(
            'sign', '--ks', $listenKeystore, '--ks-key-alias', 'listen', '--ks-pass', 'env:LISTEN_APK_STORE_PASSWORD',
            '--lineage', $listenLineage, '--rotation-min-sdk-version', '28', '--v1-signing-enabled', 'false',
            '--v2-signing-enabled', 'false', '--v3-signing-enabled', 'true', '--v4-signing-enabled', 'false',
            '--out', $listenApk, $listenBuiltApk
        )
        & $listenSigner @listenSigningArgs
        if ($LASTEXITCODE -ne 0) { throw 'APK signing failed.' }
    } finally {
        [Array]::Clear($listenPassword)
        Remove-Item Env:LISTEN_APK_STORE_PASSWORD -ErrorAction SilentlyContinue
    }
} else {
    $listenApk = Join-Path $listenOutput "Listen-$listenVersion.apk"
    Copy-Item -LiteralPath $listenBuiltApk -Destination $listenApk
    if ((Get-FileHash -LiteralPath $listenApk).Hash -ne (Get-FileHash -LiteralPath $listenBuiltApk).Hash) {
        throw 'The packaged APK differs from the built APK.'
    }
}
& $listenSigner verify --verbose $listenApk
if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }

$listenHash = (Get-FileHash -LiteralPath $listenApk -Algorithm SHA256).Hash.ToLowerInvariant()
$listenChecksums = @("$listenHash  $(Split-Path -Leaf $listenApk)")
if ($Release) {
    $listenManifestPath = Join-Path $listenOutput 'listen-update.json'
    $listenSignaturePath = Join-Path $listenOutput 'listen-update.sig'
    $listenMetadata = [ordered]@{
        version = $listenVersion
        androidVersionCode = $listenVersionCode
        androidSha256 = $listenHash
    }
    $listenManifest = [Text.Encoding]::UTF8.GetBytes(($listenMetadata | ConvertTo-Json -Compress))
    $listenKey = [Security.Cryptography.RSA]::Create()
    try {
        $listenPrivate = [Security.Cryptography.ProtectedData]::Unprotect(
            [IO.File]::ReadAllBytes((Join-Path $listenKeys 'feed-signing.dpapi')), $null, $listenScope)
        try {
            $listenBytesRead = 0
            $listenKey.ImportPkcs8PrivateKey($listenPrivate, [ref]$listenBytesRead)
        } finally { [Array]::Clear($listenPrivate) }
        $listenPublicKey = Join-Path $PSScriptRoot 'app\src\main\res\raw\listen_update_key.der'
        if ([Convert]::ToBase64String($listenKey.ExportSubjectPublicKeyInfo()) -cne
            [Convert]::ToBase64String([IO.File]::ReadAllBytes($listenPublicKey))) {
            throw 'The manifest signing key differs from the public key in the APK.'
        }
        $listenSignature = $listenKey.SignData($listenManifest, [Security.Cryptography.HashAlgorithmName]::SHA256,
            [Security.Cryptography.RSASignaturePadding]::Pkcs1)
        [IO.File]::WriteAllBytes($listenManifestPath, $listenManifest)
        [IO.File]::WriteAllBytes($listenSignaturePath, $listenSignature)
    } finally { $listenKey.Dispose() }
    foreach ($listenAsset in $listenManifestPath,$listenSignaturePath) {
        $listenDigest = (Get-FileHash -LiteralPath $listenAsset).Hash.ToLowerInvariant()
        $listenChecksums += "$listenDigest  $(Split-Path -Leaf $listenAsset)"
    }
}
$listenChecksums | Set-Content -LiteralPath (Join-Path $listenOutput 'SHA256.txt') -Encoding ascii
Get-Item -LiteralPath $listenApk | Select-Object FullName, Length
Write-Output "SHA-256 $listenHash"
