# Windows x64, JDK 17, Rust MSVC and Inno Setup 6. Builds only, never installs.
# From the repository root: .\desktop\packaging\build-live-test.ps1 -Version 0.2.1
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^\d+\.\d+\.\d+$')][string]$Version,
    [string]$Iscc,
    [string]$SpeechModelDir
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
    if ($SpeechModelDir) {
        # k2-fsa/sherpa-onnx asr-models, sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8.tar.bz2.
        # Verify each file before shipping. The app itself never downloads model files.
        $hashes = @{
            'encoder.int8.onnx' = '269C3819B33395C9A85B68AFA6378D76CB52CCB2F38CB9E657285C23E0A1EBE8'
            'decoder.int8.onnx' = '0222A86147299D4DEE90EDF95B6D13827EDB42AD8B7C9CF0B2582F030937C0B5'
            'joiner.int8.onnx'  = 'CBD02F3696E9944970111FB439D9C3FD365A80374565F13F2B9C7007D253FC98'
            'tokens.txt'        = 'D58544679EA4BC6AC563D1F545EB7D474BD6CFA467F0A6E2C1DC1C7D37E3C35D'
        }
        $model = Join-Path $image 'app\live-asr'
        New-Item -ItemType Directory -Force -Path $model | Out-Null
        foreach ($name in $hashes.Keys) {
            $inputFile = Join-Path $SpeechModelDir $name
            if ((Get-FileHash -LiteralPath $inputFile -Algorithm SHA256).Hash -ne $hashes[$name]) {
                throw "Unexpected speech model file $name."
            }
            Copy-Item -LiteralPath $inputFile -Destination $model -Force
        }
        Copy-Item -LiteralPath "$PSScriptRoot\live-asr-notice.txt" -Destination $model -Force
    }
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
