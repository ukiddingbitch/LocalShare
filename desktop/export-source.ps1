param([string]$AndroidRoot = (Join-Path $PSScriptRoot '..\android'))
$ErrorActionPreference = 'Stop'
$AndroidRoot = (Resolve-Path -LiteralPath $AndroidRoot).Path
$exportRoot = Join-Path $PSScriptRoot ('build\source-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
$exportProject = Join-Path $exportRoot 'LocalShareDesktop'
New-Item -ItemType Directory -Path $exportProject | Out-Null
$files = @('build.gradle.kts','settings.gradle.kts','gradle.properties','gradlew','gradlew.bat','build.ps1','build.sh','export-source.ps1','README.md','THIRD_PARTY_NOTICES.md','LICENSE','.gitignore')
foreach ($file in $files) { Copy-Item -LiteralPath (Join-Path $PSScriptRoot $file) -Destination $exportProject }
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'src'),(Join-Path $PSScriptRoot 'gradle'),(Join-Path $PSScriptRoot 'licenses'),(Join-Path $PSScriptRoot 'artwork'),(Join-Path $PSScriptRoot 'tools') -Destination $exportProject -Recurse
$sharedCore = Join-Path $exportProject 'shared\core'
New-Item -ItemType Directory -Path $sharedCore | Out-Null
Copy-Item -LiteralPath (Join-Path $AndroidRoot 'core\build.gradle.kts') -Destination $sharedCore
Copy-Item -LiteralPath (Join-Path $AndroidRoot 'core\src') -Destination $sharedCore -Recurse
Copy-Item -LiteralPath (Join-Path $AndroidRoot 'shared\web') -Destination (Join-Path $exportProject 'shared') -Recurse
$manifest = @{}
Get-ChildItem -LiteralPath (Join-Path $exportProject 'shared') -Recurse -File | ForEach-Object {
    $relative = $_.FullName.Substring($exportProject.Length + 1).Replace('\','/')
    $manifest[$relative] = (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
}
$manifest | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $exportProject 'SHARED-SOURCE-MANIFEST.json') -Encoding utf8
Compress-Archive -LiteralPath $exportProject -DestinationPath (Join-Path $exportRoot 'LocalShareDesktop-1.1.1-source.zip')
Write-Output $exportRoot
