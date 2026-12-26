# The contents of this file are subject to the terms of the Common Development and
# Distribution License (the License). You may not use this file except in compliance with the
# License.
#
# You can obtain a copy of the License at legal/CDDLv1.0.txt. See the License for the
# specific language governing permission and limitations under the License.
#
# When distributing Covered Software, include this CDDL Header Notice in each file and include
# the License file at legal/CDDLv1.0.txt. If applicable, add the following below the CDDL
# Header, with the fields enclosed by brackets [] replaced by your own identifying
# information: "Portions copyright [year] [name of copyright owner]".
#
# Copyright 2026 3A Systems, LLC.

$ErrorActionPreference = 'Stop'

# Give the self-test real files to clean up, but intercept both executable paths
# in its scope so no service is registered and no native build is needed.
function Copy-Item([string[]]$Path, [string]$Destination) {
    Microsoft.PowerShell.Management\Copy-Item @PSBoundParameters
    $state.Service = "$Destination\opendj_service.exe"
    Set-Alias -Scope 1 -Name "$Destination\winlauncher.exe" -Value Invoke-Stub
    Set-Alias -Scope 1 -Name $state.Service -Value Invoke-Stub
}

function Invoke-Stub($command) {
    $code = switch ($command) {
        'start-and-wait' { 105 }
        'create'         { 0 }
        'request-start'  { $StartCode }
        'remove'         { $state.Removals++; $RemoveCode }
        default          { throw "Unexpected command '$command'" }
    }
    Set-Variable -Scope 1 -Name LASTEXITCODE -Value $code
}

function Remove-Item([string]$LiteralPath, [switch]$Recurse, [switch]$Force) {
    if ($LiteralPath -eq $state.Service) {
        $state.Attempts++
        if ($state.Attempts -eq 1) {
            # The low word of this exception's HRESULT is ERROR_ACCESS_DENIED (5).
            throw [UnauthorizedAccessException]::new('Access denied')
        }
    }
    Microsoft.PowerShell.Management\Remove-Item @PSBoundParameters
}

function Invoke-Startup([int]$StartCode, [int]$RemoveCode) {
    $state = @{ Removals = 0; Attempts = 0 }
    try {
        & "$PSScriptRoot/selftest-windows-start.ps1" -NativeDirectory $sandbox `
            -WarningVariable warnings -WarningAction SilentlyContinue
    } catch {
        $state.Failure = $_.Exception.Message
    }
    if ($state.Removals -ne 1) {
        throw "Expected one remove call, got $($state.Removals). $($state.Failure)"
    }
    if ($RemoveCode -ne 0 -and $state.Attempts -ne 0) {
        throw 'The self-test tried to delete the executable after service removal failed'
    }
    if ($RemoveCode -ne 0 -and -not (Test-Path -LiteralPath $state.Service -PathType Leaf)) {
        throw 'The service executable is missing after failed removal'
    }
    $state.Warnings = $warnings
    return $state
}

$originalTemp = $env:TEMP
$sandbox = [IO.Directory]::CreateTempSubdirectory('OpenDJ-cleanup-').FullName
try {
    $env:TEMP = $sandbox
    New-Item -ItemType File "$sandbox/winlauncher.exe", "$sandbox/opendj_service.exe" | Out-Null

    # Only the failed file deletion should be repeated.
    $retry = Invoke-Startup -StartCode 105 -RemoveCode 0
    if ($retry.Failure -or $retry.Warnings -or $retry.Attempts -ne 2) {
        throw "Expected successful cleanup after two deletion attempts, got $($retry.Attempts). $($retry.Failure)"
    }
    if (Get-ChildItem -LiteralPath $sandbox -Directory) {
        throw 'The self-test left its instance directory behind after a successful retry'
    }

    $both = Invoke-Startup -StartCode 2 -RemoveCode 3
    if ($both.Failure -ne 'Service startup returned 2, expected 105' -or
        $both.Warnings.Count -ne 1 -or $both.Warnings[0] -notlike '*Service removal returned 3') {
        throw "Expected startup failure and cleanup warning. Error '$($both.Failure)', warnings '$($both.Warnings)'"
    }

    $cleanup = Invoke-Startup -StartCode 105 -RemoveCode 3
    if ($cleanup.Failure -ne 'Service removal returned 3' -or $cleanup.Warnings) {
        throw "Expected cleanup failure. Error '$($cleanup.Failure)', warnings '$($cleanup.Warnings)'"
    }
} finally {
    $env:TEMP = $originalTemp
    Microsoft.PowerShell.Management\Remove-Item -LiteralPath $sandbox -Recurse -Force
}
