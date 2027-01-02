# What a Flutter web build goes through before trulysuite.com serves it at
# /<remoteDir>/ (/app/<short>/): ONE copy (DESIGN DECISION #1), dot-sourced
# by deploy.ps1 (Publish-Folder, Publish-Loading) on this PC, and run by the
# GitHub web builds (tools\github\web_build.yml, 2026-12-21) on their runner,
# whose published bundle serverws serves as it is. Moved here out of
# deploy.ps1 on 2026-12-21. PowerShell 5.1 and 7 (Windows and Linux) alike:
# paths with "/".
#
#   . .\web_folder_prepare.ps1
#   Invoke-WebFolderPrepare <a COPY of the build folder> app/one
#
# Needs web_loading.html and web_prepare.mjs beside this file, and node.

# Puts web_loading.html's "Loading <name>…" spinner right after <body> in
# the Flutter web app page [pageFile] (the user asked, 2026-12-02: "add a
# loading <app name> spinner to all web apps"). The name is the page's
# <title> without its " Web". True when the page was changed; a page that
# has one already, or is not a Flutter web app's, is left as it is.
function Add-LoadingSpinner([string]$pageFile) {
    $loadingFile = Join-Path $PSScriptRoot 'web_loading.html'
    if (-not (Test-Path -LiteralPath $pageFile) -or -not (Test-Path $loadingFile)) { return $false }
    $h = [IO.File]::ReadAllText($pageFile, [Text.Encoding]::UTF8)
    if ($h -match 'id="truly-loading"' -or $h -notmatch 'flutter_bootstrap\.js' -or $h -notmatch '<body[^>]*>') { return $false }
    $name = 'the app'
    if ($h -match '<title>\s*([^<]+?)\s*</title>') { $name = ($Matches[1] -replace '\s+Web$', '') }
    $block = [IO.File]::ReadAllText($loadingFile, [Text.Encoding]::UTF8).Replace('{{NAME}}', [Net.WebUtility]::HtmlEncode($name)).TrimEnd()
    $h = [regex]::Replace($h, '(<body[^>]*>)', { param($x) $x.Groups[1].Value + "`n" + $block }, 1)
    [IO.File]::WriteAllText($pageFile, $h, (New-Object Text.UTF8Encoding($false)))
    return $true
}

# Prepares the web build in $dest (changed in place: give it a copy) to be
# served at /$remoteDir/.
function Invoke-WebFolderPrepare([string]$dest, [string]$remoteDir) {
    $utf8 = New-Object Text.UTF8Encoding($false)
    $remoteDir = $remoteDir.Trim('/')
    # The transcriber's model carried for phones and Windows is never read
    # by a browser, which downloads its own: left out of a web app.
    $whisper = Join-Path $dest 'assets/packages/truly_transcriber/assets/whisper'
    if (Test-Path $whisper) { Remove-Item $whisper -Recurse -Force }
    # Debugging symbols (*.symbols) are left out: no browser asks for them.
    Get-ChildItem $dest -Recurse -File -Filter '*.symbols' | Remove-Item -Force
    # The camera's guard on every web app that has it (truly_ui's
    # camera_guard.js), put into the page here so no app's index.html has
    # to remember it.
    $guard = 'assets/packages/truly_ui/assets/camera_guard.js'
    $pageFile = Join-Path $dest 'index.html'
    if ((Test-Path (Join-Path $dest $guard)) -and (Test-Path $pageFile)) {
        $h = [IO.File]::ReadAllText($pageFile)
        if ($h -notmatch 'camera_guard\.js') {
            $tag = "<script src=`"$guard`"></script>"
            $h = [regex]::Replace($h, '(<script src="flutter_bootstrap\.js")', { param($x) $tag + "`n  " + $x.Groups[1].Value }, 1)
            if ($h -notmatch 'camera_guard\.js') { $h = $h.Replace('</head>', "  $tag`n</head>") }
            [IO.File]::WriteAllText($pageFile, $h)
        }
    }
    # "Loading <the app's name>…" with a spinner while the app downloads,
    # on every web app (the user asked, 2026-12-02), put into the page here
    # from web_loading.html so no app's index.html has to carry it. The
    # name is the page's <title> without its " Web"; a page with its own
    # #truly-loading (Truly One's) keeps it.
    Add-LoadingSpinner $pageFile | Out-Null
    # The page's <base href> is where it goes up, whatever the build was
    # given (2026-11-22: the web apps moved to /app/<short name>/ and
    # /web/<short name>/; a build made for its old place still works here).
    if (Test-Path $pageFile) {
        $h = [IO.File]::ReadAllText($pageFile)
        $based = [regex]::Replace($h, '<base href="[^"]*"', "<base href=`"/$remoteDir/`"", 1)
        if ($based -ne $h) { [IO.File]::WriteAllText($pageFile, $based) }
    }
    # The icons' addresses carry the icon's fingerprint, so a new icon is a
    # new address (an installed web app kept its old icon otherwise).
    $manifest = Join-Path $dest 'manifest.json'
    $big = Join-Path $dest 'icons/Icon-512.png'
    if ((Test-Path $manifest) -and (Test-Path $big)) {
        $v = (Get-FileHash -LiteralPath $big -Algorithm SHA256).Hash.Substring(0, 10).ToLower()
        $m = [IO.File]::ReadAllText($manifest)
        $m = [regex]::Replace($m, '"src":\s*"(icons/[^"?]+)(\?v=[^"]*)?"', { param($x) '"src": "' + $x.Groups[1].Value + '?v=' + $v + '"' })
        [IO.File]::WriteAllText($manifest, $m)
        if (Test-Path $pageFile) {
            $h = [IO.File]::ReadAllText($pageFile)
            $h = [regex]::Replace($h, '(href="(?:icons/[^"?]+|favicon\.png))(\?v=[^"]*)?"', { param($x) $x.Groups[1].Value + '?v=' + $v + '"' })
            [IO.File]::WriteAllText($pageFile, $h)
        }
    }
    # The build's moment written into version.json: the home page shows
    # each web app's date from that file's Last-Modified, and with the
    # same version and build number the file never changed, so it never
    # went up again and the page kept the first date (the user asked,
    # 2026-11-05: "Is something wrong with the dates on the releases?").
    $versionFile = Join-Path $dest 'version.json'
    if (Test-Path $versionFile) {
        try {
            $vj = [IO.File]::ReadAllText($versionFile) | ConvertFrom-Json
            $vj | Add-Member -NotePropertyName built -NotePropertyValue ((Get-Date).ToString('yyyy-MM-ddTHH:mm:sszzz')) -Force
            [IO.File]::WriteAllText($versionFile, ($vj | ConvertTo-Json -Compress), $utf8)
        } catch { Write-Host "   version.json left as built: $_" }
    }
    # The app's code asked for by its fingerprint (?v=, so a new build is
    # downloaded at once and the same one kept), and best Brotli and gzip
    # copies made once here, which serverws sends as they are (the user
    # asked, 2026-12-01: the app took most of a minute to arrive).
    & node (Join-Path $PSScriptRoot 'web_prepare.mjs') $dest
    if ($LASTEXITCODE -ne 0) { throw "web_prepare.mjs failed (exit $LASTEXITCODE)" }
}
