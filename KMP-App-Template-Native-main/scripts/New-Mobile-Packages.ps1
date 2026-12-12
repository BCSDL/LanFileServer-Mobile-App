[CmdletBinding()]
param(
    [switch]$SkipBuild,
    [switch]$DevOnly
)

$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$root = (Resolve-Path (Join-Path $scriptDir "..")).Path
$distDir = Join-Path $root "dist"
$signingDir = Join-Path $root "local-signing"
$releaseUnsigned = Join-Path $root "androidApp\build\outputs\apk\release\androidApp-release-unsigned.apk"
$alignedApk = Join-Path $distDir "LanFileServer-Mobile-release-aligned.apk"
$releaseApk = Join-Path $distDir "LanFileServer-Mobile-release.apk"
$devZip = Join-Path $distDir "LanFileServer-Mobile-Dev.zip"

function New-RandomPassword {
    $bytes = New-Object byte[] 24
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $rng.GetBytes($bytes)
    } finally {
        $rng.Dispose()
    }
    return [Convert]::ToBase64String($bytes)
}

function Get-AndroidSdkDir {
    if ($env:ANDROID_HOME -and (Test-Path $env:ANDROID_HOME)) {
        return $env:ANDROID_HOME
    }
    if ($env:ANDROID_SDK_ROOT -and (Test-Path $env:ANDROID_SDK_ROOT)) {
        return $env:ANDROID_SDK_ROOT
    }
    $localProperties = Join-Path $root "local.properties"
    if (Test-Path $localProperties) {
        $sdkLine = Get-Content $localProperties | Where-Object { $_ -match "^sdk\.dir=" } | Select-Object -First 1
        if ($sdkLine) {
            $sdkDir = ($sdkLine -replace "^sdk\.dir=", "").Replace('\:', ':').Replace('\', '\')
            if (Test-Path $sdkDir) {
                return $sdkDir
            }
        }
    }
    throw "未找到 Android SDK，请设置 ANDROID_HOME 或在 local.properties 中配置 sdk.dir。"
}

function Get-BuildTool {
    param(
        [Parameter(Mandatory = $true)][string]$ToolName
    )
    $sdkDir = Get-AndroidSdkDir
    $buildToolsDir = Join-Path $sdkDir "build-tools"
    foreach ($dir in Get-ChildItem $buildToolsDir -Directory | Sort-Object Name -Descending) {
        $candidate = Join-Path $dir.FullName $ToolName
        if (Test-Path $candidate) {
            return $candidate
        }
    }
    throw "未找到 $ToolName，请确认 Android SDK Build Tools 已安装。"
}

function Get-KeyTool {
    $command = Get-Command keytool -ErrorAction SilentlyContinue
    if ($command) {
        return $command.Source
    }
    if ($env:JAVA_HOME) {
        $candidate = Join-Path $env:JAVA_HOME "bin\keytool.exe"
        if (Test-Path $candidate) {
            return $candidate
        }
    }
    throw "未找到 keytool，请确认 JDK 已安装。"
}

function Get-SigningConfig {
    New-Item -ItemType Directory -Force -Path $signingDir | Out-Null
    $configPath = Join-Path $signingDir "release-signing.properties"
    $keyStore = Join-Path $signingDir "lanfileserver-mobile-local-release.jks"

    if (Test-Path $configPath) {
        $props = @{}
        Get-Content $configPath | ForEach-Object {
            if ($_ -match "^\s*([^#][^=]+)=(.*)$") {
                $props[$matches[1].Trim()] = $matches[2].Trim()
            }
        }
        $keyPass = $props["keyPassword"]
        if ($props["storeFile"] -like "$signingDir*") {
            $keyPass = $props["storePassword"]
        }
        return @{
            StoreFile = $props["storeFile"]
            StorePass = $props["storePassword"]
            KeyAlias = $props["keyAlias"]
            KeyPass = $keyPass
        }
    }

    $storePass = New-RandomPassword
    $keyPass = $storePass
    $alias = "lanfileserver"
    @(
        "storeFile=$keyStore",
        "storePassword=$storePass",
        "keyAlias=$alias",
        "keyPassword=$keyPass"
    ) | Set-Content -Path $configPath -Encoding UTF8

    return @{
        StoreFile = $keyStore
        StorePass = $storePass
        KeyAlias = $alias
        KeyPass = $keyPass
    }
}

function Ensure-LocalKeystore {
    param(
        [Parameter(Mandatory = $true)]$Signing
    )
    if (Test-Path $Signing.StoreFile) {
        return
    }
    $keytool = Get-KeyTool
    & $keytool -genkeypair `
        -v `
        -keystore $Signing.StoreFile `
        -storepass $Signing.StorePass `
        -keypass $Signing.KeyPass `
        -alias $Signing.KeyAlias `
        -keyalg RSA `
        -keysize 2048 `
        -validity 10000 `
        -dname "CN=LanFileServer Mobile, OU=Mobile, O=BCSDL, L=Local, S=Local, C=CN"
    if ($LASTEXITCODE -ne 0) {
        throw "生成本地 release 签名密钥失败。"
    }
}

function New-DevPackage {
    $profile = Join-Path $root "harmonyApp\build-profile.json5"
    if ((Test-Path -LiteralPath $profile) -and
        (Select-String -LiteralPath $profile -Pattern 'storePassword|keyPassword|storeFile|certpath' -Quiet)) {
        throw "Local Harmony signing settings found. Remove local signing settings before packaging sources."
    }
    if (Test-Path $devZip) {
        Remove-Item -LiteralPath $devZip -Force
    }

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::Open($devZip, "Create")
    try {
        $repositoryRoot = Split-Path -Parent $root
        $excludeDirs = @(".git", ".gradle", ".kotlin", ".idea", ".vs", "build", "dist", "local-signing", "xcuserdata", ".cxx", ".externalNativeBuild")
        $excludeDirs += @(".hvigor", "oh_modules", ".preview", ".local", "signingConfigs", "node_modules")
        $excludeExtensions = @(".apk", ".aab", ".jks", ".keystore", ".ipa", ".zip", ".hap", ".app", ".p12", ".cer", ".p7b", ".csr", ".pem", ".key", ".log")
        $excludeFiles = @("local.properties", ".DS_Store")
        $rootForUri = if ($repositoryRoot.EndsWith("\")) { $repositoryRoot } else { "$repositoryRoot\" }
        $rootUri = [Uri]$rootForUri

        Get-ChildItem -Path $repositoryRoot -Recurse -File | ForEach-Object {
            $relative = [Uri]::UnescapeDataString($rootUri.MakeRelativeUri([Uri]$_.FullName).ToString())
            $parts = $relative -split "/"
            if ($parts | Where-Object { $excludeDirs -contains $_ }) {
                return
            }
            if ($excludeFiles -contains $_.Name) {
                return
            }
            if ($excludeExtensions -contains $_.Extension.ToLowerInvariant()) {
                return
            }
            [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $_.FullName, $relative, [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
        }
    } finally {
        $zip.Dispose()
    }
}

Push-Location $root
try {
    New-Item -ItemType Directory -Force -Path $distDir | Out-Null

    if ($DevOnly) {
        New-DevPackage
        Write-Host "Dev package: $devZip"
        return
    }

    if (-not $SkipBuild) {
        & ".\gradlew.bat" ":androidApp:assembleRelease" "--stacktrace"
        if ($LASTEXITCODE -ne 0) {
            throw "Release APK 构建失败。"
        }
    }

    if (-not (Test-Path $releaseUnsigned)) {
        throw "未找到未签名 release APK：$releaseUnsigned"
    }

    $signing = Get-SigningConfig
    Ensure-LocalKeystore -Signing $signing
    $zipalign = Get-BuildTool "zipalign.exe"
    $apksigner = Get-BuildTool "apksigner.bat"

    & $zipalign -p -f 4 $releaseUnsigned $alignedApk
    if ($LASTEXITCODE -ne 0) {
        throw "APK zipalign 失败。"
    }

    & $apksigner sign `
        --ks $signing.StoreFile `
        --ks-key-alias $signing.KeyAlias `
        --ks-pass "pass:$($signing.StorePass)" `
        --key-pass "pass:$($signing.KeyPass)" `
        --v4-signing-enabled false `
        --out $releaseApk `
        $alignedApk
    if ($LASTEXITCODE -ne 0) {
        throw "APK 签名失败。"
    }

    & $apksigner verify --verbose $releaseApk
    if ($LASTEXITCODE -ne 0) {
        throw "APK 签名校验失败。"
    }
    Remove-Item -LiteralPath $alignedApk -Force -ErrorAction SilentlyContinue
    Remove-Item -LiteralPath "$releaseApk.idsig" -Force -ErrorAction SilentlyContinue

    New-DevPackage

    Write-Host "Release APK: $releaseApk"
    Write-Host "Dev package: $devZip"
} finally {
    Pop-Location
}

