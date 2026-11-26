param(
    [Parameter(Mandatory = $true)][string]$StateFile
)

$ErrorActionPreference = 'Stop'
$resolvedState = [System.IO.Path]::GetFullPath($StateFile)
if (-not (Test-Path -LiteralPath $resolvedState)) {
    exit 0
}
$state = Get-Content -LiteralPath $resolvedState -Raw | ConvertFrom-Json
$ownedPids = @([int]$state.pid)
if ($state.PSObject.Properties.Name -contains 'launcherPid') {
    $ownedPids += [int]$state.launcherPid
}
foreach ($servicePid in ($ownedPids | Select-Object -Unique)) {
    $processInfo = Get-CimInstance Win32_Process -Filter "ProcessId = $servicePid" -ErrorAction SilentlyContinue
    if ($processInfo) {
        if ($processInfo.CommandLine -notlike '*sync_testset.ftp_server*') {
            throw "PID $servicePid is not the LOCALTEST FTP process; refusing to stop it"
        }
        Stop-Process -Id $servicePid -Force
    }
}
Remove-Item -LiteralPath $resolvedState -Force
