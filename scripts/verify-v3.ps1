param(
    [string]$NodeExecutable = 'node',
    [switch]$Offline
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$root = Split-Path -Parent $PSScriptRoot
Push-Location -LiteralPath $root
try {
    & (Join-Path $PSScriptRoot 'Test-BridgeConnectionStatus.ps1')
    $desktopTests = @(Get-ChildItem -LiteralPath (Join-Path $root 'desktop') -Filter '*.test.mjs' -File | ForEach-Object FullName)
    & $NodeExecutable --test @desktopTests
    python -m unittest discover -s tests -p 'test_*.py'
    Push-Location -LiteralPath (Join-Path $root 'relay')
    try { go test -count=1 ./... }
    finally { Pop-Location }
    $options = @()
    if ($Offline) { $options += '--offline' }
    & .\android\gradlew.bat -p android :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest :app:lintDebug --no-daemon --no-watch-fs @options
} finally {
    Pop-Location
}
