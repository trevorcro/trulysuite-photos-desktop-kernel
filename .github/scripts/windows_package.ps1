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

    <OutDir>\TrulySuite-<Name>-Windows.msi  an installer (New-WindowsAppMsi,
      2026-12-29), on GitHub only, for the apps marked Msi in
      build_standalone_WINDOWS_EXE.ps1's table

    <OutDir>\TrulySuite-<Name>-Windows.msix  the Microsoft Store's package
      (New-WindowsAppMsix, 2026-12-29), on GitHub only, unsigned, for Partner
      Center alone: never published

  No build number in any name (build rule 10).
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

# ---- The .msi installer (the user, 2026-12-29: "yes, add the .msi, starting
# with mail by truly") ------------------------------------------------------
# Made with WiX 5.0.2 on GitHub's runner (windows_build.yml installs it). Kept
# at 5: from 6 on WiX asks businesses for a fee, and 7 wants its licence
# accepted. Installed for the person alone, no administrator needed, into
# %LOCALAPPDATA%\Programs\<title>, with a Start menu entry; unsigned. What the
# app keeps for the person is in other folders and is never touched, by an
# upgrade or an uninstall (DESIGN DECISION #3).

# One GUID per app for ever, made from its file name: it is how a newer .msi
# finds the older one to replace. Never change this text or an app's Name.
function Get-WindowsUpgradeCode([string]$name) {
    $md5 = [System.Security.Cryptography.MD5]::Create()
    try { return [guid]::new($md5.ComputeHash([Text.Encoding]::UTF8.GetBytes("com.trulysuite.windows.msi/$name"))).ToString('D') }
    finally { $md5.Dispose() }
}

# Writes $outFile from $inside, a folder holding the app as it is installed.
# Its version is 1.0.<build number>: Windows compares only those three parts.
function New-WindowsMsiFile([string]$inside, [string]$name, [string]$title, [int]$number, [string]$icon, [string]$outFile, [string]$compression = 'high') {
    if ($number -lt 0 -or $number -gt 65535) { throw "An .msi cannot carry build number $number (0 to 65535)" }
    $wix = Join-Path $HOME '.dotnet\tools\wix.exe'
    if (-not (Test-Path $wix)) { throw 'WiX is not installed (dotnet tool install --global wix --version 5.0.2).' }
    $t = [System.Security.SecurityElement]::Escape($title)
    $files = [System.Security.SecurityElement]::Escape((Join-Path $inside '**'))
    $ico = [System.Security.SecurityElement]::Escape($icon)
    $exe = "TrulySuite-$name.exe"
    # The app opens once a person's own install ends; never on /qn or an uninstall.
    $wxs = @"
<Wix xmlns="http://wixtoolset.org/schemas/v4/wxs">
  <Package Name="$t" Manufacturer="Truly Suite" Version="1.0.$number" UpgradeCode="$(Get-WindowsUpgradeCode $name)" Scope="perUser" Compressed="yes">
    <MajorUpgrade Schedule="afterInstallInitialize" DowngradeErrorMessage="A newer version of [ProductName] is already installed." />
    <MediaTemplate EmbedCab="yes" CompressionLevel="$compression" />
    <Icon Id="AppIcon.ico" SourceFile="$ico" />
    <Property Id="ARPPRODUCTICON" Value="AppIcon.ico" />
    <Property Id="ARPURLINFOABOUT" Value="https://trulysuite.com" />
    <Property Id="ARPNOMODIFY" Value="1" />
    <StandardDirectory Id="LocalAppDataFolder">
      <Directory Id="TrulyPrograms" Name="Programs">
        <Directory Id="INSTALLFOLDER" Name="$t" />
      </Directory>
    </StandardDirectory>
    <ComponentGroup Id="AppFiles" Directory="INSTALLFOLDER">
      <Files Include="$files" />
    </ComponentGroup>
    <StandardDirectory Id="ProgramMenuFolder">
      <Component Id="StartMenu">
        <Shortcut Id="StartMenuShortcut" Name="$t" Target="[INSTALLFOLDER]$exe" WorkingDirectory="INSTALLFOLDER" />
        <RegistryValue Root="HKCU" Key="Software\Truly Suite\Installed\$name" Name="StartMenu" Type="integer" Value="1" KeyPath="yes" />
      </Component>
    </StandardDirectory>
    <Feature Id="App" Title="$t">
      <ComponentGroupRef Id="AppFiles" />
      <ComponentRef Id="StartMenu" />
    </Feature>
    <CustomAction Id="OpenApp" Directory="INSTALLFOLDER" ExeCommand="&quot;[INSTALLFOLDER]$exe&quot;" Return="asyncNoWait" />
    <InstallExecuteSequence>
      <Custom Action="OpenApp" After="InstallFinalize" Condition="UILevel &gt;= 3 AND NOT Installed" />
    </InstallExecuteSequence>
  </Package>
</Wix>
"@
    $work = Join-Path $env:TEMP ('truly-wix-' + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Force $work | Out-Null
    try {
        $source = Join-Path $work 'app.wxs'
        [IO.File]::WriteAllText($source, $wxs, (New-Object System.Text.UTF8Encoding $false))
        & $wix build $source -arch x64 -pdbtype none -intermediatefolder (Join-Path $work 'obj') -o $outFile | Out-Host
        if ($LASTEXITCODE -ne 0 -or -not (Test-Path $outFile)) { throw "WiX could not make $outFile (exit $LASTEXITCODE)" }
    } finally {
        Remove-Item $work -Recurse -Force -ErrorAction SilentlyContinue
    }
}

# msiexec, silently; its log's end on a failure.
function Invoke-Msi([string]$what, [string]$msi) {
    $log = Join-Path $env:TEMP ('truly-msi-' + [guid]::NewGuid().ToString('N') + '.log')
    $p = Start-Process msiexec.exe -ArgumentList $what, "`"$msi`"", '/qn', '/norestart', '/l*v', "`"$log`"" -Wait -PassThru
    if ($p.ExitCode -ne 0) {
        if (Test-Path $log) { Get-Content $log -Tail 60 | Out-Host }
        throw "msiexec $what $(Split-Path $msi -Leaf) failed (exit $($p.ExitCode))"
    }
    Remove-Item $log -Force -ErrorAction SilentlyContinue
}

# The files in $folder, as paths inside it. Not from Get-ChildItem's FullName:
# that spells out a shortened folder (GitHub's TEMP is C:\Users\RUNNER~1\...),
# so it does not begin with $folder (the second run, 2026-12-29).
function Get-FilesInside([string]$folder) {
    [IO.Directory]::GetFiles($folder, '*', [IO.SearchOption]::AllDirectories) | ForEach-Object { $_.Substring($folder.Length).TrimStart('\') }
}

# Really installs $older, then $msi over it, then uninstalls: throws, naming
# everything that is not as it should be. For a build machine only: it would remove
# the app from a PC that has it, so it refuses to run anywhere but on GitHub.
function Test-WindowsMsi([string]$older, [string]$msi, [string]$inside, [string]$name, [string]$title, [int]$number) {
    if ($env:GITHUB_ACTIONS -ne 'true') { throw 'Test-WindowsMsi runs on a GitHub runner only.' }
    $place = Join-Path $env:LOCALAPPDATA "Programs\$title"
    $shortcut = Join-Path ([Environment]::GetFolderPath('Programs')) "$title.lnk"
    # Windows may list an app installed for one person under HKLM too (the
    # first run, 2026-12-29: installed, and not found under HKCU alone).
    function Get-Entries {
        @('HKCU:\Software', 'HKLM:\Software', 'HKLM:\Software\WOW6432Node' |
            ForEach-Object { Get-ChildItem "$_\Microsoft\Windows\CurrentVersion\Uninstall" -ErrorAction SilentlyContinue } |
            ForEach-Object { Get-ItemProperty $_.PSPath } | Where-Object { $_.PSObject.Properties['DisplayName'] -and $_.DisplayName -eq $title })
    }
    $wrong = New-Object System.Collections.Generic.List[string]
    function Test-Installed([int]$build) {
        $before = $wrong.Count
        $entries = @(Get-Entries)
        if ($entries.Count -ne 1 -or $entries[0].DisplayVersion -ne "1.0.$build") {
            $wrong.Add("Windows lists '$title' as: $(($entries | ForEach-Object DisplayVersion) -join ', '); expected 1.0.$build once")
        }
        foreach ($f in Get-FilesInside $inside) {
            $there = New-Object IO.FileInfo (Join-Path $place $f)
            if (-not $there.Exists -or $there.Length -ne (New-Object IO.FileInfo (Join-Path $inside $f)).Length) { $wrong.Add("Build $build, not installed whole: $f") }
        }
        if (-not (Test-Path -LiteralPath $shortcut)) { $wrong.Add("No Start menu entry: $shortcut") }
        else {
            $target = (New-Object -ComObject WScript.Shell).CreateShortcut($shortcut).TargetPath
            if ($target -ne (Join-Path $place "TrulySuite-$name.exe")) { $wrong.Add("The Start menu entry opens $target") }
        }
        return $wrong.Count -eq $before
    }
    Invoke-Msi '/i' $older
    if (Test-Installed ($number - 1)) { Write-Host 'Checked: installs' }
    Invoke-Msi '/i' $msi
    if (Test-Installed $number) { Write-Host 'Checked: upgrades the older one' }
    Invoke-Msi '/x' $msi
    $left = @()
    if (@(Get-Entries).Count) { $left += 'its entry in the list of apps' }
    if (Test-Path -LiteralPath $shortcut) { $left += $shortcut }
    if (Test-Path -LiteralPath $place) { $left += $place; $left += @(Get-FilesInside $place) }
    if ($left.Count) { $wrong.Add("The uninstall left: $($left -join ', ')") } else { Write-Host 'Checked: uninstalls, nothing left' }
    if ($wrong.Count) { throw "The .msi is not right:`n$(($wrong | Select-Object -First 40) -join "`n")" }
}

# <OutDir>\TrulySuite-<Name>-Windows.msi, put there only once it was really
# installed, upgraded and uninstalled. After New-WindowsAppPackages, whose exe
# packer puts the Visual C++ runtime in $release. $icon: the app's .ico.
function New-WindowsAppMsi([string]$release, [string]$binary, [string]$name, [string]$title, [int]$number, [string]$icon, [string]$outDir) {
    if (-not (Test-Path (Join-Path $release 'vcruntime140.dll'))) { throw "No Visual C++ runtime in $release (New-WindowsAppPackages first)" }
    if ($number -lt 1) { throw "The .msi needs a build number of 1 or more, not $number" }
    $stage = Join-Path $env:TEMP ('truly-msi-' + [guid]::NewGuid().ToString('N'))
    $inside = Join-Path $stage 'app'
    try {
        New-Item -ItemType Directory -Force $stage | Out-Null
        Copy-Item $release $inside -Recurse
        Rename-Item (Join-Path $inside "$binary.exe") "TrulySuite-$name.exe"
        $older = Join-Path $stage 'older.msi'
        $made = Join-Path $stage "TrulySuite-$name-Windows.msi"
        New-WindowsMsiFile $inside $name $title ($number - 1) $icon $older 'none'
        New-WindowsMsiFile $inside $name $title $number $icon $made
        Test-WindowsMsi $older $made $inside $name $title $number
        $final = Join-Path $outDir "TrulySuite-$name-Windows.msi"
        Copy-Item $made $final -Force
        Write-Host "Made msi: $final"
        return $final
    } finally {
        Remove-Item $stage -Recurse -Force -ErrorAction SilentlyContinue
    }
}

# ---- The Microsoft Store package, .msix (the user, 2026-12-29: "yes, add the
# microsoft store package to mail") -----------------------------------------
# Made on GitHub's runner with the Windows SDK's makeappx, for the apps with
# an Msix name in build_standalone_WINDOWS_EXE.ps1's table. UNSIGNED: the
# Store signs it after its review, so nobody can install this file as it is.
# It is for Partner Center only: never published, never on trulysuite.com,
# never sent to the Store by a build (build rule 27). What the installed app
# writes under AppData is Windows' own copy for the package, and goes with an
# uninstall, as on a phone.

# The newest makeappx.exe, makepri.exe or signtool.exe of the Windows SDK.
function Get-WindowsSdkTool([string]$tool) {
    $found = Get-ChildItem "${env:ProgramFiles(x86)}\Windows Kits\10\bin\10.*\x64\$tool" -ErrorAction SilentlyContinue |
        Sort-Object { [version]$_.Directory.Parent.Name } | Select-Object -Last 1
    if (-not $found) { throw "No $tool here (the Windows SDK)" }
    return $found.FullName
}

# $picture made $size pixels square, as a PNG.
function Save-SquarePng([string]$picture, [int]$size, [string]$outFile) {
    Add-Type -AssemblyName System.Drawing
    $from = [System.Drawing.Image]::FromFile($picture)
    $to = New-Object System.Drawing.Bitmap $size, $size
    $draw = [System.Drawing.Graphics]::FromImage($to)
    try {
        $draw.InterpolationMode = 'HighQualityBicubic'
        $draw.PixelOffsetMode = 'HighQuality'
        $draw.DrawImage($from, 0, 0, $size, $size)
        $to.Save($outFile, [System.Drawing.Imaging.ImageFormat]::Png)
    } finally {
        $draw.Dispose(); $to.Dispose(); $from.Dispose()
    }
}

# Puts the manifest, the logos and their index into $inside, a folder holding
# the app as it is installed. The version is 1.0.<build number>.0: the Store
# keeps the last part for itself. $identity, $publisher and $publisherName:
# Partner Center's "Product identity" page, letter for letter.
function Add-MsixManifest([string]$inside, [string]$name, [string]$title, [int]$number, [string]$picture, [string]$identity, [string]$publisher, [string]$publisherName) {
    if ($number -lt 1 -or $number -gt 65535) { throw "An .msix cannot carry build number $number (1 to 65535)" }
    $esc = { param($s) [System.Security.SecurityElement]::Escape($s) }
    $t = & $esc $title
    $xml = @"
<?xml version="1.0" encoding="utf-8"?>
<Package xmlns="http://schemas.microsoft.com/appx/manifest/foundation/windows10" xmlns:uap="http://schemas.microsoft.com/appx/manifest/uap/windows10" xmlns:rescap="http://schemas.microsoft.com/appx/manifest/foundation/windows10/restrictedcapabilities" IgnorableNamespaces="uap rescap">
  <Identity Name="$(& $esc $identity)" Publisher="$(& $esc $publisher)" Version="1.0.$number.0" ProcessorArchitecture="x64" />
  <Properties>
    <DisplayName>$t</DisplayName>
    <PublisherDisplayName>$(& $esc $publisherName)</PublisherDisplayName>
    <Logo>StoreLogos\StoreLogo.png</Logo>
  </Properties>
  <Dependencies>
    <TargetDeviceFamily Name="Windows.Desktop" MinVersion="10.0.17763.0" MaxVersionTested="10.0.26100.0" />
  </Dependencies>
  <Resources>
    <Resource Language="en-us" />
  </Resources>
  <Applications>
    <Application Id="App" Executable="TrulySuite-$name.exe" EntryPoint="Windows.FullTrustApplication">
      <uap:VisualElements DisplayName="$t" Description="$t" BackgroundColor="transparent" Square150x150Logo="StoreLogos\Square150x150Logo.png" Square44x44Logo="StoreLogos\Square44x44Logo.png" />
    </Application>
  </Applications>
  <Capabilities>
    <Capability Name="internetClient" />
    <rescap:Capability Name="runFullTrust" />
  </Capabilities>
</Package>
"@
    # The index is made of a folder with the logos alone, so none of the app's
    # own files is taken for one.
    $work = Join-Path $env:TEMP ('truly-logos-' + [guid]::NewGuid().ToString('N'))
    $logos = Join-Path $work 'pack\StoreLogos'
    New-Item -ItemType Directory -Force $logos | Out-Null
    try {
        $manifest = Join-Path $work 'pack\AppxManifest.xml'
        [IO.File]::WriteAllText($manifest, $xml, (New-Object System.Text.UTF8Encoding $false))
        foreach ($logo in @{ StoreLogo = 50; Square44x44Logo = 44; Square150x150Logo = 150 }.GetEnumerator()) {
            foreach ($scale in 100, 200) {
                Save-SquarePng $picture ($logo.Value * $scale / 100) (Join-Path $logos "$($logo.Key).scale-$scale.png")
            }
        }
        # The taskbar's and Start's small ones, with no plate behind them.
        foreach ($size in 16, 24, 32, 48, 256) {
            Save-SquarePng $picture $size (Join-Path $logos "Square44x44Logo.targetsize-$size.png")
            Save-SquarePng $picture $size (Join-Path $logos "Square44x44Logo.targetsize-${size}_altform-unplated.png")
        }
        $makepri = Get-WindowsSdkTool 'makepri.exe'
        $config = Join-Path $work 'priconfig.xml'
        & $makepri createconfig /cf $config /dq en-US /pv 10.0.0 /o | Out-Host
        if ($LASTEXITCODE -ne 0) { throw "makepri createconfig failed (exit $LASTEXITCODE)" }
        # One index in one package, not one more for each scale.
        $settings = New-Object System.Xml.XmlDocument
        $settings.Load($config)
        foreach ($node in @($settings.DocumentElement.SelectNodes('packaging'))) { [void]$settings.DocumentElement.RemoveChild($node) }
        $settings.Save($config)
        $pri = Join-Path $work 'resources.pri'
        & $makepri new /pr (Join-Path $work 'pack') /cf $config /mn $manifest /of $pri /o | Out-Host
        if ($LASTEXITCODE -ne 0 -or -not (Test-Path $pri)) { throw "makepri new failed (exit $LASTEXITCODE)" }
        Copy-Item (Join-Path $work 'pack\*') $inside -Recurse -Force
        Copy-Item $pri $inside -Force
    } finally {
        Remove-Item $work -Recurse -Force -ErrorAction SilentlyContinue
    }
}

# Really installs a copy of $msix signed with a certificate made here for the
# minute, opens the app, and uninstalls it: throws, naming what is wrong. On
# GitHub only: it makes the machine trust that certificate meanwhile. Windows
# PowerShell, not pwsh: the Appx commands are its own.
function Test-WindowsMsix([string]$msix, [string]$inside, [string]$name, [string]$identity, [string]$publisher, [int]$number) {
    if ($env:GITHUB_ACTIONS -ne 'true') { throw 'Test-WindowsMsix runs on a GitHub runner only.' }
    $wrong = New-Object System.Collections.Generic.List[string]
    $signed = Join-Path (Split-Path $msix -Parent) 'signed-copy.msix'
    $cer = Join-Path (Split-Path $msix -Parent) 'test.cer'
    Copy-Item $msix $signed -Force
    $cert = New-SelfSignedCertificate -Type Custom -Subject $publisher -KeyUsage DigitalSignature -CertStoreLocation 'Cert:\CurrentUser\My' `
        -FriendlyName 'Truly .msix check' -TextExtension @('2.5.29.37={text}1.3.6.1.5.5.7.3.3', '2.5.29.19={text}')
    try {
        Export-Certificate -Cert $cert -FilePath $cer | Out-Null
        Import-Certificate -FilePath $cer -CertStoreLocation 'Cert:\LocalMachine\TrustedPeople' | Out-Null
        & (Get-WindowsSdkTool 'signtool.exe') sign /fd SHA256 /sha1 $cert.Thumbprint $signed | Out-Host
        if ($LASTEXITCODE -ne 0) { throw "signtool failed (exit $LASTEXITCODE)" }
        Add-AppxPackage -Path $signed
        $app = Get-AppxPackage -Name $identity
        if (-not $app) { throw "$identity did not install" }
        if ("$($app.Version)" -ne "1.0.$number.0") { $wrong.Add("Windows lists it as $($app.Version), expected 1.0.$number.0") }
        foreach ($f in Get-FilesInside $inside) {
            $there = New-Object IO.FileInfo (Join-Path $app.InstallLocation $f)
            if (-not $there.Exists) { $wrong.Add("Not installed: $f") }
        }
        if (-not $wrong.Count) { Write-Host 'Checked: installs' }
        Start-Process explorer.exe "shell:AppsFolder\$($app.PackageFamilyName)!App"
        $running = $null
        for ($i = 0; $i -lt 30 -and -not $running; $i++) {
            Start-Sleep -Seconds 1
            $running = Get-Process "TrulySuite-$name" -ErrorAction SilentlyContinue | Select-Object -First 1
        }
        if (-not $running) { $wrong.Add('It did not open') }
        else {
            Start-Sleep -Seconds 10
            $running.Refresh()
            if ($running.HasExited) { $wrong.Add("It opened and closed by itself (exit $($running.ExitCode))") }
            else {
                if (-not $running.Path.StartsWith($app.InstallLocation, [StringComparison]::OrdinalIgnoreCase)) { $wrong.Add("Another copy opened: $($running.Path)") }
                else { Write-Host 'Checked: opens and stays open' }
                Stop-Process -Id $running.Id -Force
                Start-Sleep -Seconds 2
            }
        }
        Remove-AppxPackage -Package $app.PackageFullName
        if (Get-AppxPackage -Name $identity) { $wrong.Add('Still there after the uninstall') } else { Write-Host 'Checked: uninstalls' }
    } finally {
        Remove-Item "Cert:\LocalMachine\TrustedPeople\$($cert.Thumbprint)", "Cert:\CurrentUser\My\$($cert.Thumbprint)" -Force -ErrorAction SilentlyContinue
        Remove-Item $signed, $cer -Force -ErrorAction SilentlyContinue
    }
    if ($wrong.Count) { throw "The .msix is not right:`n$(($wrong | Select-Object -First 40) -join "`n")" }
}

# <OutDir>\TrulySuite-<Name>-Windows.msix, unsigned, put there only once a
# signed copy was really installed, opened and uninstalled. After
# New-WindowsAppPackages, as the .msi. $picture: the app's icon, a big PNG.
function New-WindowsAppMsix([string]$release, [string]$binary, [string]$name, [string]$title, [int]$number, [string]$picture, [string]$identity, [string]$publisher, [string]$publisherName, [string]$outDir) {
    if (-not (Test-Path (Join-Path $release 'vcruntime140.dll'))) { throw "No Visual C++ runtime in $release (New-WindowsAppPackages first)" }
    $stage = Join-Path $env:TEMP ('truly-msix-' + [guid]::NewGuid().ToString('N'))
    $inside = Join-Path $stage 'app'
    try {
        New-Item -ItemType Directory -Force $stage, $outDir | Out-Null
        Copy-Item $release $inside -Recurse
        Rename-Item (Join-Path $inside "$binary.exe") "TrulySuite-$name.exe"
        Add-MsixManifest $inside $name $title $number $picture $identity $publisher $publisherName
        $made = Join-Path $stage "TrulySuite-$name-Windows.msix"
        & (Get-WindowsSdkTool 'makeappx.exe') pack /d $inside /p $made /o | Select-Object -Last 5 | Out-Host
        if ($LASTEXITCODE -ne 0 -or -not (Test-Path $made)) { throw "makeappx failed (exit $LASTEXITCODE)" }
        Test-WindowsMsix $made $inside $name $identity $publisher $number
        $final = Join-Path $outDir "TrulySuite-$name-Windows.msix"
        Copy-Item $made $final -Force
        Write-Host "Made msix: $final"
        return $final
    } finally {
        Remove-Item $stage -Recurse -Force -ErrorAction SilentlyContinue
    }
}
