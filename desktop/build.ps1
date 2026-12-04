param(
    [ValidateSet('Build','Test','Run','Package')][string]$Action = 'Build',
    [string]$JdkHome = $env:JAVA_HOME
)
$ErrorActionPreference = 'Stop'
Push-Location $PSScriptRoot
try {
    if ($JdkHome) { $env:JAVA_HOME = (Resolve-Path -LiteralPath $JdkHome).Path }
    if ($Action -eq 'Run') { & .\gradlew.bat run --no-daemon; exit $LASTEXITCODE }
    & .\gradlew.bat test portableLibs --no-daemon
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    if ($Action -ne 'Package') { exit 0 }
    if (!$env:JAVA_HOME -or !(Test-Path -LiteralPath "$env:JAVA_HOME\bin\jpackage.exe")) { throw 'Set JAVA_HOME to a full JDK with jlink and jpackage.' }
    $packageDir = Join-Path $PSScriptRoot ('build\packages-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
    New-Item -ItemType Directory -Path $packageDir | Out-Null
    $runtimeDir = Join-Path $packageDir 'runtime'
    & "$env:JAVA_HOME\bin\jlink.exe" --add-modules java.desktop,java.logging,java.management,java.net.http,jdk.management,jdk.crypto.ec,jdk.unsupported --strip-debug --no-header-files --no-man-pages --compress=zip-6 --output $runtimeDir
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    & "$env:JAVA_HOME\bin\jpackage.exe" --type app-image --name LocalShare --app-version 1.1.1 --icon src/main/resources/icons/localshare.ico --input build/portable-libs --main-jar LocalShareDesktop-1.1.1.jar --main-class dev.localshare.desktop.MainKt --runtime-image $runtimeDir --dest $packageDir --vendor LocalShare
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    Compress-Archive -LiteralPath (Join-Path $packageDir 'LocalShare') -DestinationPath (Join-Path $packageDir 'LocalShare-windows-x64.zip')
    Write-Output "Portable application: $packageDir\LocalShare\LocalShare.exe"
} finally { Pop-Location }
