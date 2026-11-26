param(
    [string]$JarPath = "artifact/app-under-test.jar",
    [ValidateSet("full", "smoke")][string]$Suite = "full",
    [ValidateSet("", "dev", "nightly")][string]$Preset = "",
    [ValidateRange(1, 3)][int[]]$ShardNumbers = @(1, 2, 3),
    [int]$MaxCases,
    [string]$Python = "python"
)

$ErrorActionPreference = "Stop"
$testSetRoot = [System.IO.Path]::GetFullPath($PSScriptRoot)
$resolvedJar = if ([System.IO.Path]::IsPathRooted($JarPath)) {
    [System.IO.Path]::GetFullPath($JarPath)
} else {
    [System.IO.Path]::GetFullPath((Join-Path $testSetRoot $JarPath))
}
if (-not (Test-Path -LiteralPath $resolvedJar -PathType Leaf)) {
    throw "待测 JAR 不存在: $resolvedJar"
}

$requestedShards = @($ShardNumbers | Select-Object -Unique)
$shards = @(
    @{ Name = "shard1"; Config = "config/local.shard1.json"; Seed = "2026082501" },
    @{ Name = "shard2"; Config = "config/local.shard2.json"; Seed = "2026082502" },
    @{ Name = "shard3"; Config = "config/local.shard3.json"; Seed = "2026082503" }
) | Where-Object { $requestedShards -contains [int]$_.Name.Substring(5) }
foreach ($shard in $shards) {
    $shard.ConfigPath = [System.IO.Path]::GetFullPath((Join-Path $testSetRoot $shard.Config))
    if (-not (Test-Path -LiteralPath $shard.ConfigPath -PathType Leaf)) {
        throw "分片配置不存在: $($shard.ConfigPath)。请先从对应的 .example.json 复制。"
    }
}

$timestamp = Get-Date -Format "yyyyMMdd-HHmmss"
$logRoot = Join-Path $testSetRoot "results/parallel-$timestamp"
New-Item -ItemType Directory -Path $logRoot -Force | Out-Null
$processes = @()

try {
    foreach ($shard in $shards) {
        $arguments = @(
            "-m", "sync_testset", "run",
            "--config", ('"' + $shard.ConfigPath + '"'),
            "--jar", ('"' + $resolvedJar + '"'),
            "--suite", $Suite,
            "--seed", $shard.Seed
        )
        if (-not [string]::IsNullOrWhiteSpace($Preset)) {
            $arguments += @("--preset", $Preset)
        }
        if ($PSBoundParameters.ContainsKey("MaxCases")) {
            if ($MaxCases -le 0) { throw "MaxCases 必须大于 0。" }
            $arguments += @("--max-cases", $MaxCases)
        }
        $stdout = Join-Path $logRoot "$($shard.Name).stdout.log"
        $stderr = Join-Path $logRoot "$($shard.Name).stderr.log"
        $process = Start-Process -FilePath $Python -ArgumentList $arguments `
            -WorkingDirectory $testSetRoot -WindowStyle Hidden -PassThru `
            -RedirectStandardOutput $stdout -RedirectStandardError $stderr
        $processes += [pscustomobject]@{
            Name = $shard.Name
            Seed = $shard.Seed
            Config = $shard.ConfigPath
            Process = $process
            Stdout = $stdout
            Stderr = $stderr
        }
        Write-Host "已启动 $($shard.Name)，seed=$($shard.Seed)，PID=$($process.Id)"
    }

    $records = @()
    foreach ($entry in $processes) {
        $entry.Process.WaitForExit()
        $entry.Process.Refresh()
        $records += [pscustomobject]@{
            shard = $entry.Name
            seed = $entry.Seed
            config = $entry.Config
            exitCode = $entry.Process.ExitCode
            stdout = $entry.Stdout
            stderr = $entry.Stderr
        }
        Write-Host "$($entry.Name) 完成，退出码=$($entry.Process.ExitCode)"
    }

    $summaryPath = Join-Path $logRoot "parallel-summary.json"
    @{
        jar = $resolvedJar
        suite = $Suite
        preset = if ([string]::IsNullOrWhiteSpace($Preset)) { $null } else { $Preset }
        maxCases = if ($PSBoundParameters.ContainsKey("MaxCases")) { $MaxCases } else { $null }
        startedAt = $timestamp
        shards = $records
    } | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $summaryPath -Encoding UTF8
    Write-Host "并行汇总: $summaryPath"
    if (@($records | Where-Object { $_.exitCode -ne 0 }).Count -gt 0) {
        exit 1
    }
    exit 0
}
catch {
    foreach ($entry in $processes) {
        if ($entry.Process -and -not $entry.Process.HasExited) {
            Stop-Process -Id $entry.Process.Id -Force -ErrorAction SilentlyContinue
        }
    }
    throw
}
