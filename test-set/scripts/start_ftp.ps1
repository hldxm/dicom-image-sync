param(
    [Parameter(Mandatory = $true)][string]$Root,
    [Parameter(Mandatory = $true)][string]$StateFile,
    [Parameter(Mandatory = $true)][string]$WorkingDirectory,
    [Parameter(Mandatory = $true)][string]$FaultControl,
    [int]$Port = 21210
)

$ErrorActionPreference = 'Stop'
$resolvedRoot = [System.IO.Path]::GetFullPath($Root)
$resolvedState = [System.IO.Path]::GetFullPath($StateFile)
$resolvedWorking = [System.IO.Path]::GetFullPath($WorkingDirectory)
$ownedTestRoot = [System.IO.Path]::GetFullPath((Join-Path $resolvedWorking 'work'))
if ($resolvedRoot -notlike '*test-set*work*') {
    throw "FTP root must be under test-set/work: $resolvedRoot"
}

function Test-PortListening([int]$ProbePort) {
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $iar = $client.BeginConnect('127.0.0.1', $ProbePort, $null, $null)
        $ok = $iar.AsyncWaitHandle.WaitOne(250)
        if ($ok -and $client.Connected) { return $true }
        return $false
    } catch { return $false }
    finally { $client.Close() }
}

# 1) Fast path: state file + live process + listening + root all match.
if (Test-Path -LiteralPath $resolvedState) {
    $state = Get-Content -LiteralPath $resolvedState -Raw | ConvertFrom-Json
    $existing = Get-CimInstance Win32_Process -Filter "ProcessId = $($state.pid)" -ErrorAction SilentlyContinue
    $rootMatches = ([string]$state.root -eq [string]$resolvedRoot)
    if ($existing -and $existing.CommandLine -like '*sync_testset.ftp_server*' -and `
        (Test-PortListening $Port) -and $rootMatches) {
        exit 0
    }
    Remove-Item -LiteralPath $resolvedState -Force -ErrorAction SilentlyContinue
}

# 2) Kill any LOCALTEST ftp_server on this port regardless of root
#    (stale FTP from a previous run makes new-run sources invisible).
if (Test-PortListening $Port) {
    $portOwners = @(Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue)
    foreach ($connection in $portOwners) {
        $owner = Get-CimInstance Win32_Process -Filter "ProcessId = $($connection.OwningProcess)" -ErrorAction SilentlyContinue
        if (-not $owner -or $owner.CommandLine -notlike '*sync_testset.ftp_server*') {
            throw "FTP port $Port is occupied by a non-LOCALTEST process (PID $($connection.OwningProcess))"
        }
        Stop-Process -Id $connection.OwningProcess -Force -ErrorAction SilentlyContinue
    }
}

# 3) Wait until the port is truly free (bind fails with 10048 otherwise).
$releaseDeadline = [DateTimeOffset]::Now.AddSeconds(15)
while ([DateTimeOffset]::Now -lt $releaseDeadline) {
    if (-not (Test-PortListening $Port)) { break }
    Start-Sleep -Milliseconds 200
}

# 4) Launch with absolute python path + redirected output (no console
#    inheritance issues, logs retained for diagnosis).
$stateParent = Split-Path -Parent $resolvedState
New-Item -ItemType Directory -Path $stateParent -Force | Out-Null
$arguments = @(
    '-m', 'sync_testset.ftp_server',
    '--root', $resolvedRoot,
    '--test-root', (Join-Path $resolvedWorking 'work'),
    '--fault-control', ([System.IO.Path]::GetFullPath($FaultControl)),
    '--port', $Port.ToString()
)
$pythonExe = $null
$resolved = Get-Command python -ErrorAction SilentlyContinue
if ($resolved) { $pythonExe = $resolved.Source }
if (-not $pythonExe) {
    foreach ($candidate in @(
        'D:\tools\python\python.exe',
        "$env:LOCALAPPDATA\Programs\Python\Python312\python.exe",
        'C:\Python312\python.exe',
        'C:\Python311\python.exe'
    )) {
        if (Test-Path -LiteralPath $candidate) { $pythonExe = $candidate; break }
    }
}
if (-not $pythonExe) { $pythonExe = 'python' }
$ftpStdout = Join-Path $stateParent 'ftp-server.stdout.log'
$ftpStderr = Join-Path $stateParent 'ftp-server.stderr.log'
$listenerPid = $null
$launcherPid = $null
foreach ($attempt in 1..2) {
    $process = Start-Process -FilePath $pythonExe -ArgumentList $arguments -WorkingDirectory $resolvedWorking -NoNewWindow -RedirectStandardOutput $ftpStdout -RedirectStandardError $ftpStderr -PassThru
    $launcherPid = $process.Id
    $deadline = [DateTimeOffset]::Now.AddSeconds(30)
    while ([DateTimeOffset]::Now -lt $deadline) {
        if ($process.HasExited) {
            Write-Output "attempt $attempt python exited immediately, exit code $($process.ExitCode)"
            break
        }
        if (Test-PortListening $Port) {
            $listenerPid = $process.Id
            break
        }
        Start-Sleep -Milliseconds 150
    }
    if ($listenerPid) { break }
    if (-not $process.HasExited) { Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue }
    Start-Sleep -Seconds 2
}
if (-not $listenerPid) {
    throw "LOCALTEST FTP did not listen on port $Port within 2x30 seconds (probe=tcp-connect)"
}
@{
    pid = $listenerPid
    launcherPid = $launcherPid
    root = $resolvedRoot
    startedAt = [DateTimeOffset]::Now.ToString('o')
} | ConvertTo-Json | Set-Content -LiteralPath $resolvedState -Encoding UTF8
