$ErrorActionPreference = 'Stop'
Push-Location -LiteralPath $PSScriptRoot
try {
    & go.exe build -trimpath -ldflags '-s -w' -o 'codex-remote-launcher.exe' 'launcher.go'
    if ($LASTEXITCODE) { throw 'The Windows launcher build failed.' }
    foreach ($script in 'bridge.mjs','bridge-logger.mjs','bridge-status.mjs','controller.mjs','operations.mjs','protocol.mjs','sidebar.mjs','workspace.mjs') {
        & node.exe --check $script
        if ($LASTEXITCODE) { throw "The bridge syntax check failed for $script." }
    }
    & node.exe --test 'desktop.test.mjs'
    if ($LASTEXITCODE) { throw 'The Windows bridge checks did not pass.' }
    Get-Item -LiteralPath (Join-Path $PSScriptRoot 'codex-remote-launcher.exe')
} finally { Pop-Location }
