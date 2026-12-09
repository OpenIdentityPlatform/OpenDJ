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

param([Parameter(Mandatory)][string]$NativeDirectory)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$id = [Guid]::NewGuid().ToString('N')
$serviceName = "OpenDJ-Startup-$id"
$instance = Join-Path $env:TEMP "OpenDJ startup $id"
$logs = Join-Path $instance 'logs'
$registered = $false
try {
    New-Item -ItemType Directory $logs, "$instance\bat", "$instance\lib" | Out-Null
    Copy-Item "$NativeDirectory\winlauncher.exe", "$NativeDirectory\opendj_service.exe" "$instance\lib"
    $launcher = "$instance\lib\winlauncher.exe"
    $service = "$instance\lib\opendj_service.exe"

    # A rejected JVM must leave other attempts' files alone.
    Set-Content "$logs\server.pid" 'another attempt'
    Set-Content "$logs\server.starting" 'another attempt'
    & $launcher start-and-wait $instance 30 $env:ComSpec /d /c exit /b 105
    if ($LASTEXITCODE -ne 105) { throw "Detached startup returned $LASTEXITCODE, expected 105" }
    & $launcher start-and-wait $instance 30 --quiet $env:ComSpec /d /c exit /b 105
    if ($LASTEXITCODE -ne 105) { throw "Quiet startup returned $LASTEXITCODE, expected 105" }

    # The batch child represents the service's preflight and the JVM exiting after it.
    # There is no lock at the final check, so the service must use the exit code.
    @'
@echo off
"%~dp0..\lib\winlauncher.exe" start-and-wait "%~dp0.." 30 "%ComSpec%" /d /c exit /b 105
exit /b %errorlevel%
'@ | Set-Content -Encoding ascii "$instance\bat\start-ds.bat"
    & $service create $instance $serviceName 'OpenDJ startup result self-test'
    if ($LASTEXITCODE -ne 0) { throw "Service registration returned $LASTEXITCODE" }
    $registered = $true
    & $service request-start $serviceName 30
    if ($LASTEXITCODE -ne 105) { throw "Service startup returned $LASTEXITCODE, expected 105" }

    if (Get-ChildItem $logs -Filter 'ods*.tmp') { throw 'A failed attempt left a startup marker' }
    foreach ($marker in 'server.pid', 'server.starting') {
        if ((Get-Content "$logs\$marker") -ne 'another attempt') { throw "Startup replaced $marker" }
    }
}
finally {
    if ($registered) {
        & $service remove $instance
        if ($LASTEXITCODE -ne 0) { throw "Service removal returned $LASTEXITCODE" }
    }
    if (Test-Path $instance) { Remove-Item $instance -Recurse -Force }
}
