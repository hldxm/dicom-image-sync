param(
    [Parameter(Mandatory = $true)][string]$FtpStateFile,
    [Parameter(Mandatory = $true)][string]$HangStateFile,
    [Parameter(Mandatory = $true)][string]$EventFile,
    [Parameter(Mandatory = $true)][string]$WorkingDirectory,
    [int]$Port = 21210
)

$ErrorActionPreference = 'Stop'
& "$PSScriptRoot\stop_ftp.ps1" -StateFile $FtpStateFile
$resolvedEvent = [System.IO.Path]::GetFullPath($EventFile)
if ($resolvedEvent -notmatch '[\\/]test-set[\\/]work[\\/]') { throw "Event path is outside LOCALTEST work: $resolvedEvent" }
& "$PSScriptRoot\start_hanging_endpoint.ps1" -StateFile $HangStateFile `
    -WorkingDirectory $WorkingDirectory -EventFile $resolvedEvent -Port $Port
