param(
    [Parameter(Mandatory = $true)][string]$StateFile,
    [Parameter(Mandatory = $true)][string]$WorkingDirectory,
    [Parameter(Mandatory = $true)][string]$EventFile,
    [int]$Port = 21210
)

$ErrorActionPreference = 'Stop'
$resolvedState = [System.IO.Path]::GetFullPath($StateFile)
$resolvedWorking = [System.IO.Path]::GetFullPath($WorkingDirectory)
if ($resolvedState -notmatch '[\\/]test-set[\\/]work[\\/]') {
    throw "Hanging endpoint state must be under test-set/work: $resolvedState"
}
if (Test-Path -LiteralPath $resolvedState) {
    $state = Get-Content -LiteralPath $resolvedState -Raw | ConvertFrom-Json
    $existing = Get-CimInstance Win32_Process -Filter "ProcessId = $($state.pid)" -ErrorAction SilentlyContinue
    if ($existing -and $existing.CommandLine -like '*sync_testset.hanging_endpoint*') { exit 0 }
    Remove-Item -LiteralPath $resolvedState -Force
}
$stateParent = Split-Path -Parent $resolvedState
New-Item -ItemType Directory -Path $stateParent -Force | Out-Null
$process = Start-Process -FilePath 'python' `
    -ArgumentList @(
        '-m', 'sync_testset.hanging_endpoint', '--port', $Port.ToString(),
        '--event-file', ([System.IO.Path]::GetFullPath($EventFile)),
        '--test-root', (Join-Path $resolvedWorking 'work')
    ) `
    -WorkingDirectory $resolvedWorking -WindowStyle Hidden -PassThru
@{ pid = $process.Id; port = $Port; eventFile = $EventFile; startedAt = [DateTimeOffset]::Now.ToString('o') } |
    ConvertTo-Json | Set-Content -LiteralPath $resolvedState -Encoding UTF8
Start-Sleep -Milliseconds 500
if ($process.HasExited) { throw "LOCALTEST hanging endpoint failed to start" }
