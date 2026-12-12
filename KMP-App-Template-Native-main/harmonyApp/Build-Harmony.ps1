param(
    [string]$Studio = "$env:ProgramFiles\Huawei\DevEco Studio",
    [string]$Jdk = $env:JAVA_HOME
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$environment = @{}
foreach ($key in "Path", "JAVA_HOME", "NODE_HOME", "OHPM_HOME", "DEVECO_STUDIO_HOME", "DEVECO_SDK_HOME", "OHOS_SDK_HOME") {
    $environment[$key] = [Environment]::GetEnvironmentVariable($key)
}

Push-Location $PSScriptRoot
try {
    if (!$Jdk -or !(Test-Path -LiteralPath "$Jdk\bin\javac.exe")) {
        throw "Set JAVA_HOME to a JDK 21 installation or pass -Jdk."
    }
    if (!(Test-Path -LiteralPath "$Studio\tools\hvigor\bin\hvigorw.bat")) {
        throw "DevEco Studio not found. Pass -Studio with the installation directory."
    }
    $env:DEVECO_STUDIO_HOME = $Studio
    $env:DEVECO_SDK_HOME = "$Studio\sdk"
    $env:OHOS_SDK_HOME = "$Studio\sdk\default\openharmony"
    $env:JAVA_HOME = $Jdk
    $env:Path = "$Jdk\bin;$env:SystemRoot\System32;$env:SystemRoot"

    Write-Host "Kotlin: test shared protocol and link HarmonyOS ARM64"
    & "$root\gradlew.bat" -p "$PSScriptRoot\kotlin-check" jvmTest linkDebugSharedOhosArm64 --no-daemon --console=plain --no-configuration-cache
    if ($LASTEXITCODE -ne 0) { throw "Kotlin build or tests failed." }

    $env:JAVA_HOME = "$Studio\jbr"
    $env:NODE_HOME = "$Studio\tools\node"
    $env:OHPM_HOME = "$Studio\tools\ohpm"
    $env:Path = "$env:NODE_HOME;$env:JAVA_HOME\bin;$env:OHPM_HOME\bin;$Studio\tools\hvigor\bin;$env:SystemRoot\System32;$env:SystemRoot"
    & "$env:OHPM_HOME\bin\ohpm.bat" install
    if ($LASTEXITCODE -ne 0) { throw "ohpm install failed." }
    & "$Studio\tools\hvigor\bin\hvigorw.bat" --mode module -p module=entry@default -p product=default -p buildMode=debug assembleHap --no-daemon
    if ($LASTEXITCODE -ne 0) { throw "HAP build failed." }

    $hap = Join-Path $PSScriptRoot "entry\build\default\outputs\default\entry-default-unsigned.hap"
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [IO.Compression.ZipFile]::OpenRead($hap)
    try {
        foreach ($path in "module.json", "ets/modules.abc", "libs/arm64-v8a/liblanbridge.so", "libs/arm64-v8a/liblanpolicy.so", "libs/arm64-v8a/libc++_shared.so") {
            $entry = $zip.GetEntry($path)
            if (!$entry -or $entry.Length -eq 0) { throw "HAP missing: $path" }
        }
    } finally {
        $zip.Dispose()
    }
    $dist = Join-Path $root "dist"
    New-Item -ItemType Directory -Force -Path $dist | Out-Null
    $out = Join-Path $dist "LanFileServer-Harmony-arm64-debug-unsigned.hap"
    Copy-Item -LiteralPath $hap -Destination $out -Force
    Write-Host "Unsigned HAP: $out"
    Write-Host "SHA256: $((Get-FileHash -LiteralPath $out -Algorithm SHA256).Hash)"
} finally {
    Pop-Location
    foreach ($key in $environment.Keys) {
        [Environment]::SetEnvironmentVariable($key, $environment[$key])
    }
}
