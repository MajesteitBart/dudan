# Check an installed or staged image. No settings, activation, UI, helper process or input.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^\d+\.\d+\.\d+$')][string]$Version,
    [string]$ImageDir = "$env:LOCALAPPDATA\Programs\Dudan Live Test"
)
$ErrorActionPreference = 'Stop'
$exe = Join-Path $ImageDir 'Dudan Live Test.exe'
$config = Get-Content -LiteralPath (Join-Path $ImageDir 'app\Dudan Live Test.cfg')
if ($config -cnotcontains 'app.mainclass=nl.bartvandermeeren.dudan.desktop.LiveTestLauncher') {
    throw 'Unexpected entry point. Refusing to launch.'
}
$process = Start-Process -FilePath $exe -ArgumentList '--live-test-smoke', $Version -WindowStyle Hidden -PassThru
if (-not $process.WaitForExit(30000)) {
    $process.Kill()
    throw 'Live Test smoke timed out.'
}
if ($process.ExitCode -ne 0) { throw "Live Test smoke failed with exit code $($process.ExitCode)." }
Write-Output "Dudan Live Test $Version passed version, helper and profile isolation checks."
