<#
.SYNOPSIS
  Packs a built Flutter Windows Release folder into a Truly app's two
  Windows downloads (2026-12-18): one shared copy, dot-sourced by
  build_standalone_WINDOWS_EXE.ps1 (built on this PC) and by the GitHub
  Windows build itself (tools\github\windows_build.yml: copied with
  win_pack_portable_exe.ps1 into each desktop kernel repo's .github\scripts
  by tools\apple\kernel.ps1 Copy-KernelScripts; the runner installs Enigma
  Virtual Box and publishes the two files on trulysuite.com). DESIGN
  DECISION #1: one copy.

    <OutDir>\TrulySuite-<Name>-Windows.exe  one portable exe
      (win_pack_portable_exe.ps1, Enigma Virtual Box)
    <OutDir>\TrulySuite-<Name>-Windows.zip  the same build unpacked, for a
      PC whose antivirus distrusts the packed exe: a "Truly Suite <Title>"
      folder (Truly One: "Truly One") with the exe named TrulySuite-<Name>.exe

  No build number in either name (build rule 10).
#>

# Answers @{ Exe = <path>; Zip = <path> }. $binary: the exe's name in the
# Release folder without .exe (the runner's BINARY_NAME). $folderTitle: the
# zip's folder name.
function New-WindowsAppPackages([string]$release, [string]$binary, [string]$name, [string]$folderTitle, [string]$outDir) {
    $packer = Join-Path $PSScriptRoot 'win_pack_portable_exe.ps1'
    if (-not (Test-Path (Join-Path $release "$binary.exe"))) { throw "No $binary.exe in $release" }
    New-Item -ItemType Directory -Force $outDir | Out-Null
    $packed = Join-Path $outDir "TrulySuite-$name-Windows.exe"
    if (Test-Path $packed) { Remove-Item $packed -Force }
    & powershell -NoProfile -ExecutionPolicy Bypass -File $packer -ReleaseDir $release -ExeName "$binary.exe" -OutFile $packed |
        Out-Host
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path $packed)) { throw "Packing $packed failed" }
    Write-Host "Packed exe: $packed"

    $stage = Join-Path $env:TEMP ('truly-zip-' + [guid]::NewGuid().ToString('N'))
    $inside = Join-Path $stage $folderTitle
    $zipped = Join-Path $outDir "TrulySuite-$name-Windows.zip"
    try {
        Copy-Item $release $inside -Recurse
        Rename-Item (Join-Path $inside "$binary.exe") "TrulySuite-$name.exe"
        if (Test-Path $zipped) { Remove-Item $zipped -Force }
        Compress-Archive -Path $inside -DestinationPath $zipped -CompressionLevel Optimal
        Write-Host "Packed zip: $zipped"
    } finally {
        Remove-Item $stage -Recurse -Force -ErrorAction SilentlyContinue
    }
    return @{ Exe = $packed; Zip = $zipped }
}
