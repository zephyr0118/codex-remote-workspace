param(
    [Parameter(Mandatory)][string]$ConfigFile,
    [switch]$ChainPrevious
)
$ErrorActionPreference = 'Stop'
$destination = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge'
$bundle = 'codex-remote-launcher.exe','bridge.mjs','controller.mjs','operations.mjs','protocol.mjs','sidebar.mjs','environment.ps1','uninstall.ps1'
foreach ($name in $bundle) {
    if (!(Test-Path -LiteralPath (Join-Path $PSScriptRoot $name) -PathType Leaf)) { throw "The Windows release is missing $name." }
}
$node = Get-Command node.exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
if (!$node) { throw 'Install Node.js 22 or later before enabling this bridge.' }
$nodeVersion = & $node.Source '--version'
if ($LASTEXITCODE -or $nodeVersion -notmatch '^v([0-9]+)\.' -or [int]$Matches[1] -lt 22) { throw 'The bridge requires Node.js 22 or later.' }
$pairing = [IO.File]::ReadAllText((Resolve-Path -LiteralPath $ConfigFile).Path) | ConvertFrom-Json
if ($pairing.token -isnot [string] -or $pairing.token.Length -lt 24 -or $pairing.token.Length -gt 256 -or $pairing.token -match '\s') { throw 'The desktop relay credential is invalid.' }
try {
    $keyBytes = [Convert]::FromBase64String($pairing.key)
    if ($keyBytes.Length -ne 32) { throw 'The encryption key is invalid.' }
    $address = [uri]$pairing.relayUrl
    if (!$address.IsAbsoluteUri -or $address.UserInfo -or $address.Query -or $address.Fragment) { throw 'Invalid URL' }
    if ($address.Scheme -ne 'wss' -and !($address.Scheme -eq 'ws' -and $address.IsLoopback)) { throw 'Invalid URL' }
    if ($address.AbsolutePath -notin '/', '/v1/desktop') { throw 'Invalid URL' }
} catch { throw 'Check the relay URL and end-to-end encryption key in the local desktop pairing file.' }
finally { if ($keyBytes) { [Array]::Clear($keyBytes, 0, $keyBytes.Length) } }

[void][IO.Directory]::CreateDirectory($destination)
$release = Join-Path $destination 'codex-remote-launcher.exe'
$restore = Join-Path $destination 'rollback.json'
$active = [Environment]::GetEnvironmentVariable('CODEX_CLI_PATH', 'User')
$previous = $active
if ($active -eq $release -and (Test-Path -LiteralPath $restore)) {
    $previous = (Get-Content -LiteralPath $restore -Raw | ConvertFrom-Json).previous
}
if ($ChainPrevious -and (!$previous -or $previous -notmatch '^(?:[a-z]:\\|\\\\)' -or !(Test-Path -LiteralPath $previous -PathType Leaf) -or $previous -eq $release -or $previous -notmatch '\.exe$')) {
    throw 'The previous Codex executable override is unavailable for chaining.'
}
if ($PSScriptRoot -ne $destination) {
    foreach ($name in $bundle) { Copy-Item -LiteralPath (Join-Path $PSScriptRoot $name) -Destination $destination -Force }
}
$settings = @{relayUrl = $pairing.relayUrl; token = $pairing.token; key = $pairing.key}
if ($ChainPrevious) { $settings.chainPrevious = $previous }
[IO.File]::WriteAllText((Join-Path $destination 'desktop-pairing.json'), ($settings | ConvertTo-Json -Compress))
[IO.File]::WriteAllText((Join-Path $destination 'runtime.json'), (@{nodePath = $node.Source} | ConvertTo-Json -Compress))
[IO.File]::WriteAllText($restore, (@{previous = $previous} | ConvertTo-Json -Compress))
if ($active -ne $release) {
    . (Join-Path $destination 'environment.ps1')
    Set-BridgeEnvironment $release
}
Write-Output 'Windows bridge installed. Quit the existing Codex window completely and reopen it from its usual Windows shortcut.'
