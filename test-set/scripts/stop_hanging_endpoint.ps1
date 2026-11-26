param([Parameter(Mandatory = $true)][string]$StateFile)

$ErrorActionPreference = 'Stop'
$resolvedState = [System.IO.Path]::GetFullPath($StateFile)
if (-not (Test-Path -LiteralPath $resolvedState)) { exit 0 }
$state = Get-Content -LiteralPath $resolvedState -Raw | ConvertFrom-Json
$process = Get-CimInstance Win32_Process -Filter "ProcessId = $($state.pid)" -ErrorAction SilentlyContinue
if ($process) {
    if ($process.CommandLine -notlike '*sync_testset.hanging_endpoint*') {
        throw "Refusing to stop PID $($state.pid): command line is not LOCALTEST hanging endpoint"
    }
    Stop-Process -Id $state.pid -Force
}
Remove-Item -LiteralPath $resolvedState -Force
