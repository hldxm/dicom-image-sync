[CmdletBinding()]
param(
    [ValidateSet("smoke", "full")]
    [string]$Suite = "smoke",

    [long]$Seed = 2026082501,

    [string]$JarPath = "artifact/app-under-test.jar",

    [string]$ConfigPath = "config/local.json",

    [string]$Python = "python",

    [int]$MaxCases,

    [int]$FileLimit,

    [string]$Families,

    [string]$Cases,

    [ValidateSet("dev", "nightly")]
    [string]$Preset,

    [string]$Profile
)

$ErrorActionPreference = "Stop"
$testSetRoot = $PSScriptRoot

# 新终端里免手工 dot-source：未设置测试凭据时自动加载本地环境变量脚本
if ([string]::IsNullOrWhiteSpace($env:LOCALTEST_ACK)) {
    $envScript = Join-Path $testSetRoot "set-testset-env.ps1"
    if (Test-Path -LiteralPath $envScript -PathType Leaf) {
        . $envScript
    }
}

function Resolve-TestPath {
    param([Parameter(Mandatory = $true)][string]$Value)

    if ([System.IO.Path]::IsPathRooted($Value)) {
        return [System.IO.Path]::GetFullPath($Value)
    }
    return [System.IO.Path]::GetFullPath((Join-Path $testSetRoot $Value))
}

$resolvedJar = Resolve-TestPath -Value $JarPath
$resolvedConfig = Resolve-TestPath -Value $ConfigPath

if (-not (Test-Path -LiteralPath $resolvedJar -PathType Leaf)) {
    throw "未找到被测 JAR：$resolvedJar"
}
if (-not (Test-Path -LiteralPath $resolvedConfig -PathType Leaf)) {
    throw "未找到本地配置：$resolvedConfig。请先复制 config/local.example.json 为 config/local.json 并完成环境配置。"
}

$arguments = @(
    "-m", "sync_testset", "run",
    "--config", $resolvedConfig,
    "--jar", $resolvedJar,
    "--suite", $Suite,
    "--seed", $Seed
)
if ($PSBoundParameters.ContainsKey("MaxCases")) {
    $arguments += @("--max-cases", $MaxCases)
}
if ($PSBoundParameters.ContainsKey("FileLimit")) {
    $arguments += @("--file-limit", $FileLimit)
}
if (-not [string]::IsNullOrWhiteSpace($Profile)) {
    $resolvedProfile = Resolve-TestPath -Value $Profile
    $arguments += @("--profile", $resolvedProfile)
}
$selectorCount = @(@($Families, $Cases, $Preset) | Where-Object { -not [string]::IsNullOrWhiteSpace($_) }).Count
if ($selectorCount -gt 1) {
    throw "Families、Cases、Preset 三者互斥，只能指定一个。"
}
if (-not [string]::IsNullOrWhiteSpace($Families)) {
    $arguments += @("--families", $Families)
}
if (-not [string]::IsNullOrWhiteSpace($Cases)) {
    $arguments += @("--cases", $Cases)
}
if (-not [string]::IsNullOrWhiteSpace($Preset)) {
    $arguments += @("--preset", $Preset)
}

Push-Location $testSetRoot
try {
    & $Python @arguments
    if ($LASTEXITCODE -ne 0) {
        throw "测试运行失败，退出码：$LASTEXITCODE"
    }
}
finally {
    Pop-Location
}
