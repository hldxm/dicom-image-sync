param(
    [Parameter(Mandatory = $true)][string]$FtpRoot,
    [Parameter(Mandatory = $true)][string]$FtpStateFile,
    [Parameter(Mandatory = $true)][string]$HangStateFile,
    [Parameter(Mandatory = $true)][string]$FaultControl,
    [Parameter(Mandatory = $true)][string]$WorkingDirectory,
    [int]$Port = 21210
)

$ErrorActionPreference = 'Stop'
& "$PSScriptRoot\stop_hanging_endpoint.ps1" -StateFile $HangStateFile
& "$PSScriptRoot\start_ftp.ps1" -Root $FtpRoot -StateFile $FtpStateFile `
    -FaultControl $FaultControl -WorkingDirectory $WorkingDirectory -Port $Port
