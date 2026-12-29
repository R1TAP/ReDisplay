param(
    [Parameter(Mandatory)][string]$SourceRoot,
    [Parameter(Mandatory)][string]$BuildRoot,
    [Parameter(Mandatory)][string]$OutputRoot,
    [string]$GuiModules,
    [string]$MakeNsis
)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath $SourceRoot).Path
$BuildRoot = (Resolve-Path -LiteralPath $BuildRoot).Path
if (!$GuiModules) { $GuiModules = Join-Path $root 'GUI\node_modules' }
$electron = Join-Path $GuiModules 'electron\dist'
$rcedit = Join-Path $GuiModules 'rcedit\bin\rcedit-x64.exe'
$hostExe = Join-Path $BuildRoot 'bin\ReDisplayHost.exe'
$apk = Join-Path $BuildRoot 'Client\ReDisplay.apk'
$package = Get-Content -Raw -LiteralPath "$root\GUI\package.json" | ConvertFrom-Json
$version = $package.version
if ($version -notmatch '^(\d+\.\d+\.\d+)(?:-demo\.(\d+))?$') { throw 'Expected x.y.z or x.y.z-demo.n.' }
$revision = if ($Matches[2]) { $Matches[2] } else { '0' }
$releaseVersion = $Matches[1]
$fileVersion = "$releaseVersion.$revision"

foreach ($file in @("$electron\electron.exe", $rcedit, $hostExe, $apk)) {
    if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "Missing $file" }
}
$hostVersion = (& $hostExe --version).Trim()
$expectedHost = if ($package.hostVersion) { $package.hostVersion } else { $version }
if ($hostVersion -ne "ReDisplay Host $expectedHost") { throw "Expected Host $expectedHost for package $version." }

New-Item -ItemType Directory -Force -Path $OutputRoot | Out-Null
$OutputRoot = (Resolve-Path -LiteralPath $OutputRoot).Path
$name = "ReDisplay-v$version-Win64"
$target = Join-Path $OutputRoot $name
$zip = "$target.zip"
$setup = Join-Path $OutputRoot "ReDisplay-v$version-Setup-Win64.exe"
if ((Test-Path -LiteralPath $target) -or (Test-Path -LiteralPath $zip) -or (Test-Path -LiteralPath $setup)) {
    throw "Output already exists. Use -OutputRoot to stage a new copy."
}

New-Item -ItemType Directory -Force -Path "$target\resources\app\assets", "$target\resources\bin", "$target\resources\Client" | Out-Null
Get-ChildItem -LiteralPath $electron | Where-Object Name -notin 'electron.exe', 'resources' |
    Copy-Item -Destination $target -Recurse
Copy-Item -LiteralPath "$electron\electron.exe" -Destination "$target\ReDisplay.exe"

Copy-Item -LiteralPath $hostExe -Destination "$target\resources\bin"
Copy-Item -LiteralPath "$root\Host\config.default.ini" -Destination "$target\resources\bin\config.ini"
Copy-Item -LiteralPath $apk -Destination "$target\resources\Client"
Copy-Item -LiteralPath "$root\Driver" -Destination "$target\resources" -Recurse
Copy-Item -LiteralPath "$root\GUI\main.js", "$root\GUI\diagnostics.js", "$root\GUI\adb-tools.js", "$root\GUI\discovery.js", "$root\GUI\preload.js", "$root\GUI\i18n.js", "$root\GUI\profiles.js", "$root\GUI\telemetry.js",
    "$root\GUI\package.json", "$root\GUI\src" -Destination "$target\resources\app" -Recurse
foreach ($asset in 'icon.ico', 'icon.png', 'tray.ico', 'tray.png') {
    Copy-Item -LiteralPath "$root\GUI\assets\$asset" -Destination "$target\resources\app\assets"
}
Copy-Item -LiteralPath "$root\GUI\assets\fonts" -Destination "$target\resources\app\assets" -Recurse
Copy-Item -LiteralPath "$root\LICENSE" -Destination "$target\LICENSE.ReDisplay"
Copy-Item -LiteralPath "$root\NOTICE.md" -Destination $target
$portableReadme = (Get-Content -Raw -Encoding UTF8 -LiteralPath "$root\README.md").Replace('GUI/assets/icon.png','resources/app/assets/icon.png').Replace('(LICENSE)','(LICENSE.ReDisplay)')
[IO.File]::WriteAllText("$target\README.md", $portableReadme)
Get-ChildItem -LiteralPath $root -Filter 'V*-发行说明.md' -File | Copy-Item -Destination $target

$metadata = @('--set-icon', "$root\GUI\assets\icon.ico", '--set-file-version', $fileVersion,
    '--set-product-version', $fileVersion, '--set-version-string', 'ProductName', 'ReDisplay',
    '--set-version-string', 'FileDescription', "ReDisplay $version")
& $rcedit "$target\ReDisplay.exe" @metadata
if ($LASTEXITCODE -ne 0) { throw "rcedit failed ($LASTEXITCODE)" }
Add-Type -AssemblyName System.IO.Compression.FileSystem
[IO.Compression.ZipFile]::CreateFromDirectory($target, $zip, [IO.Compression.CompressionLevel]::Optimal, $true, [Text.Encoding]::UTF8)
if ($MakeNsis) {
    $MakeNsis = (Resolve-Path -LiteralPath $MakeNsis).Path
    $uninstall = Join-Path $target '..\ReDisplay-uninstall-files.nsh'
    $payload = @(Get-ChildItem -LiteralPath $target -File -Recurse -Force)
    $directories = Get-ChildItem -LiteralPath $target -Directory -Recurse -Force | Sort-Object { -$_.FullName.Length }
    $commands = @(foreach ($file in $payload) {
        $relative = $file.FullName.Substring($target.Length).Replace('$', '$$')
        'Delete "$INSTDIR' + $relative + '"'
    })
    $commands += @(foreach ($directory in $directories) {
        $relative = $directory.FullName.Substring($target.Length).Replace('$', '$$')
        'RMDir "$INSTDIR' + $relative + '"'
    })
    [IO.File]::WriteAllLines($uninstall, [string[]]$commands, [Text.UTF8Encoding]::new($true))
    try {
        & $MakeNsis /V2 "/DAPP_VERSION=$version" "/DFILE_VERSION=$fileVersion" "/DPAYLOAD=$target" "/DSETUP_OUTPUT=$setup" "/DUNINSTALL_LIST=$uninstall" "$root\Build\installer.nsi"
        if ($LASTEXITCODE -ne 0 -or !(Test-Path -LiteralPath $setup -PathType Leaf)) { throw "NSIS failed ($LASTEXITCODE)." }
    } finally {
        Remove-Item -LiteralPath $uninstall
    }
    Write-Host "Built $setup"
}
$checksums = Join-Path $OutputRoot 'SHA256SUMS.txt'
$artifacts = @($zip)
if ($MakeNsis) { $artifacts += $setup }
$artifactNames = @($artifacts | ForEach-Object { Split-Path -Leaf $_ })
$entries = @(foreach ($file in $artifacts) {
    $hash = (Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash.ToLowerInvariant()
    "$hash  $(Split-Path -Leaf $file)"
})
if (Test-Path -LiteralPath $checksums -PathType Leaf) {
    $entries = @(Get-Content -LiteralPath $checksums |
        Where-Object { $_ -and ($_ -split '  ', 2)[-1] -notin $artifactNames }) + $entries
}
[IO.File]::WriteAllLines($checksums, [string[]]$entries)
Write-Host "Built $zip"
