# 一键部署新包 + 部署检查 + 前哨用例。
# 用法：
#   .\deploy-jar.ps1                 # 自动取 ..\main\target 下最新的 jar
#   .\deploy-jar.ps1 -JarPath <路径> # 显式指定新包
#   .\deploy-jar.ps1 -SkipSentinel   # 只部署+检查，不跑前哨 4 例
# 全部通过后，一条命令进入冒烟/全量：
#   .\run-test.ps1 -Suite smoke
#   .\run-test.ps1 -Suite full
[CmdletBinding()]
param(
    [string]$JarPath,
    [string]$Python = "python",
    [int]$KeepBackups = 5,
    [switch]$SkipSentinel
)

$ErrorActionPreference = "Stop"
$testSetRoot = $PSScriptRoot
$artifactJar = Join-Path $testSetRoot "artifact\app-under-test.jar"
$buildTarget = Join-Path (Split-Path $testSetRoot -Parent) "main\target"
$localConfig = Join-Path $testSetRoot "config\local.json"
$envScript = Join-Path $testSetRoot "set-testset-env.ps1"

function Write-Step {
    param([string]$Message)
    Write-Host ""
    Write-Host "==> $Message" -ForegroundColor Cyan
}

function Resolve-SourcePath {
    param([Parameter(Mandatory = $true)][string]$Value)
    if ([System.IO.Path]::IsPathRooted($Value)) {
        return [System.IO.Path]::GetFullPath($Value)
    }
    return [System.IO.Path]::GetFullPath((Join-Path $testSetRoot $Value))
}

# ---- 1. 定位新包 ----
Write-Step "定位新包"
if (-not [string]::IsNullOrWhiteSpace($JarPath)) {
    $sourceJar = Resolve-SourcePath -Value $JarPath
    if (-not (Test-Path -LiteralPath $sourceJar -PathType Leaf)) {
        throw "未找到指定的新包：$sourceJar"
    }
}
else {
    if (-not (Test-Path -LiteralPath $buildTarget -PathType Container)) {
        throw "未找到构建输出目录：$buildTarget。请用 -JarPath 显式指定新包路径。"
    }
    $newest = Get-ChildItem -LiteralPath $buildTarget -Filter "*.jar" -File |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($null -eq $newest) {
        throw "构建输出目录里没有 jar：$buildTarget"
    }
    $sourceJar = $newest.FullName
}
Write-Host "新包：$sourceJar"

# ---- 2. 同包检测 ----
if (Test-Path -LiteralPath $artifactJar -PathType Leaf) {
    $newHash = (Get-FileHash -LiteralPath $sourceJar -Algorithm SHA256).Hash
    $oldHash = (Get-FileHash -LiteralPath $artifactJar -Algorithm SHA256).Hash
    if ($newHash -eq $oldHash) {
        throw "新包与当前 artifact\app-under-test.jar 的 SHA256 完全一致，没有可部署的变更。"
    }
}

# ---- 3. 备份旧包并部署新包 ----
Write-Step "备份旧包并部署"
if (Test-Path -LiteralPath $artifactJar -PathType Leaf) {
    $backupDir = Join-Path $testSetRoot "artifact\backup"
    New-Item -ItemType Directory -Force -Path $backupDir | Out-Null
    $stamp = Get-Date -Format "yyyyMMdd-HHmmss"
    Copy-Item -LiteralPath $artifactJar -Destination (Join-Path $backupDir "app-under-test-$stamp.jar")
    Get-ChildItem -LiteralPath $backupDir -Filter "app-under-test-*.jar" -File |
        Sort-Object Name -Descending | Select-Object -Skip $KeepBackups | Remove-Item -Force
    Write-Host "旧包已备份到 artifact\backup（保留最近 $KeepBackups 份）"
}
Copy-Item -LiteralPath $sourceJar -Destination $artifactJar -Force

$sourceItem = Get-Item -LiteralPath $sourceJar
$deployedHash = (Get-FileHash -LiteralPath $artifactJar -Algorithm SHA256).Hash
@{
    source     = $sourceJar
    buildTime  = $sourceItem.LastWriteTime.ToString("s")
    sizeBytes  = $sourceItem.Length
    sha256     = $deployedHash
    deployedAt = (Get-Date -Format "s")
} | ConvertTo-Json | Set-Content -Encoding UTF8 (Join-Path $testSetRoot "artifact\deployed.json")
Write-Host ("已部署为 artifact\app-under-test.jar（构建时间 {0}，{1:N0} 字节）" -f $sourceItem.LastWriteTime, $sourceItem.Length)
Write-Host "SHA256: $deployedHash"

# ---- 4. 环境变量 ----
if (Test-Path -LiteralPath $envScript -PathType Leaf) {
    . $envScript
}

# ---- 5. 框架自测 ----
Write-Step "框架自测（不启动被测 JAR）"
Push-Location $testSetRoot
try {
    & $Python -m sync_testset selftest
    if ($LASTEXITCODE -ne 0) {
        throw "框架自测未通过（退出码 $LASTEXITCODE），已中止。被测 JAR 未启动。"
    }
}
finally {
    Pop-Location
}

# ---- 6. 制品契约门禁 + 两个数据库连通 ----
Write-Step "制品契约门禁 + 两库连通"
Push-Location $testSetRoot
try {
    & $Python -m sync_testset preflight --config $localConfig --jar $artifactJar --connect
    if ($LASTEXITCODE -ne 0) {
        throw "preflight 未通过（退出码 $LASTEXITCODE），已中止。上面的 JSON 里列出了 blocker。"
    }
}
finally {
    Pop-Location
}

# ---- 7. 前哨用例 ----
if (-not $SkipSentinel) {
    Write-Step "前哨 4 例：正常注册 / FTP_BLOCKED / 注册后可见性验证异常 ×2"
    $sentinelCases = "A01-0001,C02-0001,D14-0001,D14-0002"
    $output = @()
    Push-Location $testSetRoot
    try {
        $output = & $Python -m sync_testset run --config $localConfig --jar $artifactJar --suite full --cases $sentinelCases 2>&1
        $exit = $LASTEXITCODE
    }
    finally {
        Pop-Location
    }
    $output | ForEach-Object { "$_" }
    if ($exit -ne 0) {
        throw "前哨运行异常（退出码 $exit），已中止。"
    }
    $doneLine = ($output | ForEach-Object { "$_" } | Where-Object { $_ -match '^\[done\] ' -and $_ -match '(PASS|FAIL|BLOCKED)=' } | Select-Object -Last 1)
    if (-not $doneLine) {
        throw "前哨运行没有产出 [done] 汇总行，视为失败。"
    }
    $failCount = 0
    $blockedCount = 0
    $failMatch = [regex]::Match($doneLine, 'FAIL=(\d+)')
    $blockedMatch = [regex]::Match($doneLine, 'BLOCKED=(\d+)')
    if ($failMatch.Success) { $failCount = [int]$failMatch.Groups[1].Value }
    if ($blockedMatch.Success) { $blockedCount = [int]$blockedMatch.Groups[1].Value }
    if ($failCount -gt 0 -or $blockedCount -gt 0) {
        throw "前哨有 FAIL=$failCount BLOCKED=$blockedCount，已中止，不要进入冒烟/全量。失败明细见上方 results 路径。"
    }
    Write-Host "前哨 4/4 通过。"
}

# ---- 8. 收尾 ----
Write-Host ""
Write-Host "新包部署 + 检查 + 前哨全部通过。" -ForegroundColor Green
Write-Host "接下来一条命令："
Write-Host "  冒烟： .\run-test.ps1 -Suite smoke"
Write-Host "  全量： .\run-test.ps1 -Suite full"
