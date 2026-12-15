# Windows x64, JDK 17, Rust MSVC and Inno Setup 6. Builds only, never installs.
# From the repository root: .\desktop\packaging\build-live-test.ps1 -Version 0.2.1
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^\d+\.\d+\.\d+$')][string]$Version,
    [string]$Iscc
)
$ErrorActionPreference = 'Stop'
if (-not $Iscc) {
    $Iscc = @(
        "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe"
        (Join-Path ([Environment]::GetFolderPath('ProgramFilesX86')) 'Inno Setup 6\ISCC.exe')
        (Get-Command ISCC.exe -ErrorAction SilentlyContinue).Source
    ) | Where-Object { $_ -and (Test-Path -LiteralPath $_ -PathType Leaf) } | Select-Object -First 1
}
if (-not $Iscc) { throw 'Supply the Inno Setup 6 compiler with -Iscc.' }
$desktop = Split-Path -Parent $PSScriptRoot
$image = Join-Path $desktop 'build\compose\binaries\main\app\Dudan Live Test'
$output = Join-Path $desktop 'build\live-test'
Push-Location (Split-Path -Parent $desktop)
try {
    & .\gradlew.bat "-Pdudan.liveTestVersion=$Version" :desktop:createDistributable
    if ($LASTEXITCODE -ne 0) { throw 'Failed to build the Live Test image.' }
    Copy-Item -LiteralPath "$desktop\native\dudan-live-win\target\release\dudan-live-helper.exe" -Destination "$image\app\dudan-live-helper.exe" -Force
    & "$PSScriptRoot\test-live-test.ps1" -Version $Version -ImageDir $image
    New-Item -ItemType Directory -Force -Path $output | Out-Null
    & $Iscc /Q "/DLiveVersion=$Version" "/DImageDir=$image" "/O$output" "$PSScriptRoot\live-test.iss"
    if ($LASTEXITCODE -ne 0) { throw 'Inno Setup compilation failed.' }
    $installer = Get-Item -LiteralPath "$output\Dudan-Live-Test-$Version-Setup.exe"
    $hash = (Get-FileHash -LiteralPath $installer.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
    "$hash  $($installer.Name)" | Set-Content -Encoding Ascii -LiteralPath "$($installer.FullName).sha256"
    Write-Output $installer.FullName
} finally {
    Pop-Location
}
