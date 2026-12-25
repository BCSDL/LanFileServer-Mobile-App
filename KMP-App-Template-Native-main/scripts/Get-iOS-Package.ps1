[CmdletBinding()]
param()

$ErrorActionPreference = "Stop"
$repo = "BCSDL/LanFileServer-Mobile-App"
$name = "LanFileServer-iOS-unsigned"
$root = Split-Path -Parent $PSScriptRoot

if (!(Get-Command gh -ErrorAction SilentlyContinue)) {
    throw "请先安装 GitHub CLI 并执行 gh auth login。"
}

# 只取主干手动打包任务，不接收 PR 或模拟器构建产物。
$json = gh run list -R $repo --branch main --workflow build-ios-ipa.yml --event workflow_dispatch --limit 1 --json databaseId,headSha,status,conclusion,url
if ($LASTEXITCODE) { throw "查询失败，请检查网络和 gh auth status。" }
$run = $json | ConvertFrom-Json | Select-Object -First 1
if (!$run) { throw "尚无真机构建，请先在 GitHub Actions 运行 iOS unsigned IPA。" }
Write-Host "$($run.url)  $($run.headSha)"
if ($run.status -ne "completed") {
    Write-Host "真机包仍在构建，请在任务完成后再次运行。"
    exit 2
}
if ($run.conclusion -ne "success") {
    throw "最新任务未成功完成：$($run.status) $($run.conclusion)。不会自动改用旧版。"
}

$dir = Join-Path $root "dist\ios\$($run.databaseId)"
$ipa = Join-Path $dir "$name.ipa"
$checksum = "$ipa.sha256"
if (!(Test-Path -LiteralPath $ipa) -or !(Test-Path -LiteralPath $checksum)) {
    gh run download $run.databaseId -R $repo --name $name --dir $dir
    if ($LASTEXITCODE) { throw "下载失败，如产物已过期，请重新运行真机构建。" }
}
$expected = (Get-Content -LiteralPath $checksum -TotalCount 1) -split '\s+'
# 使用 Windows PowerShell 5.1 自带的 .NET，避免依赖 Get-FileHash 的模块加载路径。
$sha = [System.Security.Cryptography.SHA256]::Create()
try {
    $stream = [System.IO.File]::OpenRead($ipa)
    try {
        $actual = [BitConverter]::ToString($sha.ComputeHash($stream)).Replace("-", "")
    } finally {
        $stream.Dispose()
    }
} finally {
    $sha.Dispose()
}
if ($expected[0] -notmatch '^[a-fA-F0-9]{64}$' -or $expected[1] -cne "$name.ipa" -or
    $actual -ne $expected[0]) {
    throw "IPA 校验失败，请勿安装。请检查下载目录：$dir"
}
Write-Host "SHA-256 校验通过。将以下未签名真机包拖入 Sidelight："
Write-Host $ipa
