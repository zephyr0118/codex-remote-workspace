$ErrorActionPreference = 'Stop'
Push-Location -LiteralPath $PSScriptRoot
try {
    & go.exe build -trimpath -ldflags '-s -w' -o 'codex-remote-launcher.exe' 'launcher.go'
    if ($LASTEXITCODE) { throw 'The Windows launcher build failed.' }
    & go.exe test launcher.go launcher_test.go
    if ($LASTEXITCODE) { throw 'The Windows launcher checks did not pass.' }
    foreach ($script in 'account-switch.mjs','app-server-invocation.mjs','cockpit-adapter.mjs','cockpit-switch-worker.mjs',
        'bridge.mjs','bridge-logger.mjs','bridge-status.mjs','controller.mjs','operations.mjs','protocol.mjs','sidebar.mjs','workspace.mjs') {
        & node.exe --check $script
        if ($LASTEXITCODE) { throw "The bridge syntax check failed for $script." }
    }
    $tests = (Get-ChildItem -LiteralPath $PSScriptRoot -Filter '*.test.mjs' -File).FullName
    & node.exe --test @tests
    if ($LASTEXITCODE) { throw 'The Windows bridge checks did not pass.' }
    Get-Item -LiteralPath (Join-Path $PSScriptRoot 'codex-remote-launcher.exe')
} finally { Pop-Location }
