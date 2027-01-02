# Packs a Flutter Windows Release folder into one portable exe with Enigma Virtual Box.
# Usage: win_pack_portable_exe.ps1 -ReleaseDir <runner\Release> -ExeName <name.exe> -OutFile <out.exe>
param(
    [Parameter(Mandatory)] [string] $ReleaseDir,
    [Parameter(Mandatory)] [string] $ExeName,
    [Parameter(Mandatory)] [string] $OutFile
)
$ErrorActionPreference = 'Stop'

$console = @(
    "${env:ProgramFiles(x86)}\Enigma Virtual Box\enigmavbconsole.exe",
    "$env:ProgramFiles\Enigma Virtual Box\enigmavbconsole.exe"
) | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $console) { throw 'Enigma Virtual Box is not installed (winget install Enigma.VirtualBox).' }

$ReleaseDir = (Resolve-Path $ReleaseDir).Path
$inputExe = Join-Path $ReleaseDir $ExeName
if (-not (Test-Path $inputExe)) { throw "Missing $inputExe - build the Release first." }

# Visual C++ runtime, so the exe starts on PCs without the redistributable.
foreach ($dll in 'msvcp140.dll', 'vcruntime140.dll', 'vcruntime140_1.dll') {
    Copy-Item "$env:SystemRoot\System32\$dll" $ReleaseDir -Force
}

function Esc([string] $s) { [System.Security.SecurityElement]::Escape($s) }

# One <File> node per file (Type 2) or folder (Type 3), mirroring the Release folder.
function Get-Nodes([string] $dir) {
    $sb = New-Object System.Text.StringBuilder
    foreach ($item in Get-ChildItem -LiteralPath $dir -Force) {
        if ($item.PSIsContainer) {
            [void]$sb.Append("<File><Type>3</Type><Name>$(Esc $item.Name)</Name><Action>0</Action>" +
                "<OverwriteDateTime>False</OverwriteDateTime><OverwriteAttributes>False</OverwriteAttributes>" +
                "<HideFromDialogs>0</HideFromDialogs><Files>$(Get-Nodes $item.FullName)</Files></File>")
        } elseif ($item.FullName -ne $inputExe) {
            [void]$sb.Append("<File><Type>2</Type><Name>$(Esc $item.Name)</Name><File>$(Esc $item.FullName)</File>" +
                "<ActiveX>False</ActiveX><ActiveXInstall>False</ActiveXInstall><Action>0</Action>" +
                "<OverwriteDateTime>False</OverwriteDateTime><OverwriteAttributes>False</OverwriteAttributes>" +
                "<PassCommandLine>False</PassCommandLine><HideFromDialogs>0</HideFromDialogs></File>")
        }
    }
    $sb.ToString()
}

$evb = @"
<?xml version="1.0" encoding="windows-1252"?>
<>
  <InputFile>$(Esc $inputExe)</InputFile>
  <OutputFile>$(Esc $OutFile)</OutputFile>
  <Files>
    <Enabled>True</Enabled>
    <DeleteExtractedOnExit>False</DeleteExtractedOnExit>
    <CompressFiles>True</CompressFiles>
    <Files>
      <File><Type>3</Type><Name>%DEFAULT FOLDER%</Name><Action>0</Action><OverwriteDateTime>False</OverwriteDateTime><OverwriteAttributes>False</OverwriteAttributes><HideFromDialogs>0</HideFromDialogs><Files>$(Get-Nodes $ReleaseDir)</Files></File>
    </Files>
  </Files>
  <Registries><Enabled>False</Enabled><Registries><Registry><Type>1</Type><Virtual>True</Virtual><Name>Classes</Name><ValueType>0</ValueType><Value/><Registries/></Registry><Registry><Type>1</Type><Virtual>True</Virtual><Name>User</Name><ValueType>0</ValueType><Value/><Registries/></Registry><Registry><Type>1</Type><Virtual>True</Virtual><Name>Machine</Name><ValueType>0</ValueType><Value/><Registries/></Registry><Registry><Type>1</Type><Virtual>True</Virtual><Name>Users</Name><ValueType>0</ValueType><Value/><Registries/></Registry><Registry><Type>1</Type><Virtual>True</Virtual><Name>Config</Name><ValueType>0</ValueType><Value/><Registries/></Registry></Registries></Registries>
  <Packaging><Enabled>False</Enabled></Packaging>
  <Options><ShareVirtualSystem>False</ShareVirtualSystem><MapExecutableWithTemporaryFile>True</MapExecutableWithTemporaryFile><TemporaryFileMask/><AllowRunningOfVirtualExeFiles>True</AllowRunningOfVirtualExeFiles><ProcessesOfAnyPlatforms>False</ProcessesOfAnyPlatforms></Options>
  <Storage><Files><Enabled>False</Enabled><Folder>%DEFAULT FOLDER%\</Folder><RandomFileNames>False</RandomFileNames><EncryptContent>False</EncryptContent></Files></Storage>
</>
"@

$evbPath = Join-Path $env:TEMP ([IO.Path]::GetFileNameWithoutExtension($OutFile) + '.evb')
[IO.File]::WriteAllText($evbPath, $evb, [Text.Encoding]::GetEncoding(1252))

& $console $evbPath
if ($LASTEXITCODE -ne 0 -or -not (Test-Path $OutFile)) { throw "Enigma Virtual Box failed (exit $LASTEXITCODE)." }
Write-Host "Portable exe: $OutFile"
