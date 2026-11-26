param(
    [Parameter(Mandatory = $true)][ValidateSet('readonly', 'writable')][string]$Mode,
    [Parameter(Mandatory = $true)][string]$Root,
    [Parameter(Mandatory = $true)][string]$StateFile
)

# Root may carry several ';' separated per-case final subtrees; ACL each of them
# instead of the whole shared final store (hundreds of thousands of files make a
# store-wide inheritable ACE take minutes). State file format: one "<full path><TAB><sddl>" line per root.

$ErrorActionPreference = 'Stop'
$resolvedState = [System.IO.Path]::GetFullPath($StateFile)
if ($resolvedState -notmatch '[\\/]test-set[\\/]work[\\/]') { throw "ACL state is outside LOCALTEST work: $resolvedState" }

$resolvedRoots = @()
foreach ($item in ($Root -split ';')) {
    $trimmed = $item.Trim()
    if (-not $trimmed) { continue }
    $full = [System.IO.Path]::GetFullPath($trimmed)
    if ($full -notmatch '[\\/]test-set[\\/]work[\\/]') { throw "Final root is outside LOCALTEST work: $full" }
    $resolvedRoots += $full
}
if ($resolvedRoots.Count -eq 0) { throw "No final root was supplied" }

if ($Mode -eq 'readonly') {
    if (Test-Path -LiteralPath $resolvedState) { exit 0 }
    foreach ($rootPath in $resolvedRoots) {
        New-Item -ItemType Directory -Path $rootPath -Force | Out-Null
    }
    New-Item -ItemType Directory -Path (Split-Path -Parent $resolvedState) -Force | Out-Null
    $identity = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
    $rights = [System.Security.AccessControl.FileSystemRights]::CreateFiles `
        -bor [System.Security.AccessControl.FileSystemRights]::CreateDirectories `
        -bor [System.Security.AccessControl.FileSystemRights]::WriteData `
        -bor [System.Security.AccessControl.FileSystemRights]::AppendData `
        -bor [System.Security.AccessControl.FileSystemRights]::Delete `
        -bor [System.Security.AccessControl.FileSystemRights]::DeleteSubdirectoriesAndFiles
    $inheritance = [System.Security.AccessControl.InheritanceFlags]::ContainerInherit `
        -bor [System.Security.AccessControl.InheritanceFlags]::ObjectInherit
    $lines = @()
    foreach ($rootPath in $resolvedRoots) {
        $acl = Get-Acl -LiteralPath $rootPath
        $sddl = $acl.GetSecurityDescriptorSddlForm([System.Security.AccessControl.AccessControlSections]::All)
        $lines += "$rootPath`t$sddl"
    }
    # Persist the saved SDDLs before applying any deny so the writable pass can
    # always recover, even if a later Set-Acl fails halfway.
    Set-Content -LiteralPath $resolvedState -Value $lines -Encoding UTF8
    foreach ($rootPath in $resolvedRoots) {
        $acl = Get-Acl -LiteralPath $rootPath
        $rule = New-Object System.Security.AccessControl.FileSystemAccessRule(
            $identity, $rights, $inheritance,
            [System.Security.AccessControl.PropagationFlags]::None,
            [System.Security.AccessControl.AccessControlType]::Deny
        )
        $acl.AddAccessRule($rule) | Out-Null
        Set-Acl -LiteralPath $rootPath -AclObject $acl
    }
    exit 0
}

if (Test-Path -LiteralPath $resolvedState) {
    foreach ($line in (Get-Content -LiteralPath $resolvedState -Encoding UTF8)) {
        if (-not $line) { continue }
        $parts = $line -split "`t", 2
        if ($parts.Count -ne 2) { continue }
        $rootPath = $parts[0]
        $sddl = $parts[1].Trim()
        if ($resolvedRoots -notcontains $rootPath) { continue }
        $original = Get-Acl -LiteralPath $rootPath
        $original.SetSecurityDescriptorSddlForm($sddl)
        Set-Acl -LiteralPath $rootPath -AclObject $original
    }
    Remove-Item -LiteralPath $resolvedState -Force
}
exit 0
