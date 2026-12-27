[CmdletBinding(DefaultParameterSetName = 'Install')]
param(
    [Parameter(Mandatory, ParameterSetName = 'Install')][string]$ConfigFile,
    [Parameter(ParameterSetName = 'Install')][switch]$ChainPrevious,
    [Parameter(ParameterSetName = 'Install')][string]$NodePath,
    [Parameter(Mandatory, ParameterSetName = 'Update')][switch]$UpdateOnly
)
$ErrorActionPreference = 'Stop'
$destination = Join-Path $env:LOCALAPPDATA 'CodexRemoteBridge'
$bundle = 'codex-remote-launcher.exe','account-switch.mjs','app-server-invocation.mjs','cockpit-adapter.mjs',
    'cockpit-switch-worker.mjs','bridge.mjs','bridge-logger.mjs','bridge-status.mjs','bridge-updater.mjs','cockpit-launcher.mjs',
    'controller.mjs','operations.mjs','protocol.mjs','sidebar.mjs','workspace.mjs','environment.ps1','uninstall.ps1'
if ($UpdateOnly) {
    $targets = @()
    if (Test-Path -LiteralPath (Join-Path $destination 'desktop-pairing.json') -PathType Leaf) {
        $targets += $destination
    }
    $packagesRoot = Join-Path $env:LOCALAPPDATA 'Packages'
    if (Test-Path -LiteralPath $packagesRoot -PathType Container) {
        Get-ChildItem -LiteralPath $packagesRoot -Directory -Filter 'OpenAI.Codex*' -ErrorAction SilentlyContinue | ForEach-Object {
            $virt = Join-Path $_.FullName 'LocalCache\Local\CodexRemoteBridge'
            if (Test-Path -LiteralPath (Join-Path $virt 'desktop-pairing.json') -PathType Leaf) {
                $targets += $virt
            }
        }
    }
    $targets = @($targets | Select-Object -Unique)
    if ($targets.Count -eq 0) {
        throw 'The existing Windows bridge pairing could not be found.'
    }
    $queue = if ($env:CODEX_REMOTE_COCKPIT_QUEUE) { $env:CODEX_REMOTE_COCKPIT_QUEUE }
        else { Join-Path $env:USERPROFILE '.codex-remote-workspace\cockpit-switch' }
    if ([IO.Path]::IsPathRooted($queue)) {
        $workerHome = $queue + '-worker'
        if (Test-Path -LiteralPath (Join-Path $workerHome 'Start-CockpitSwitchWorker.ps1') -PathType Leaf) {
            # The activation helper is read on each switch. The supervisor
            # itself is reloaded on the next Windows sign-in.
            foreach ($script in 'Start-InstalledCodex.ps1','Start-CockpitSwitchWorker.ps1','cockpit-adapter.mjs','cockpit-switch-worker.mjs') {
                $target = Join-Path $workerHome $script
                $staged = $target + '.' + [guid]::NewGuid().ToString('N') + '.tmp'
                $backup = $staged + '.previous'
                try {
                    Copy-Item -LiteralPath (Join-Path $PSScriptRoot $script) -Destination $staged
                    if (Test-Path -LiteralPath $target -PathType Leaf) { [IO.File]::Replace($staged, $target, $backup) }
                    else { [IO.File]::Move($staged, $target) }
                } finally {
                    foreach ($file in $staged, $backup) {
                        if (Test-Path -LiteralPath $file -PathType Leaf) { Remove-Item -LiteralPath $file -Force }
                    }
                }
            }
        }
    }
    $modules = $bundle | Where-Object { $_ -like '*.mjs' -or $_ -in 'environment.ps1','uninstall.ps1' }
    foreach ($name in $modules) {
        if (!(Test-Path -LiteralPath (Join-Path $PSScriptRoot $name) -PathType Leaf)) {
            throw "The Windows release is missing $name."
        }
    }
    # The Go launcher also classifies app-server invocations. Updating just
    # the JavaScript modules leaves old launchers bypassing the bridge.
    $cpu = if ($env:PROCESSOR_ARCHITEW6432) { $env:PROCESSOR_ARCHITEW6432 } else { $env:PROCESSOR_ARCHITECTURE }
    $arch = if ($cpu -eq 'ARM64') { 'arm64' } else { 'x64' }
    $launcher = Join-Path $PSScriptRoot "$arch/codex-remote-launcher.exe"
    if (Test-Path -LiteralPath $launcher -PathType Leaf) { $modules = @($modules) + 'codex-remote-launcher.exe' }
    foreach ($dir in $targets) {
        foreach ($name in $modules) {
            $source = if ($name -eq 'codex-remote-launcher.exe') { $launcher } else { Join-Path $PSScriptRoot $name }
            $target = Join-Path $dir $name
            $staged = Join-Path $dir ('.update-' + [Guid]::NewGuid().ToString('N'))
            $backup = $staged + '.previous'
            try {
                Copy-Item -LiteralPath $source -Destination $staged
                if (Test-Path -LiteralPath $target -PathType Leaf) { [IO.File]::Replace($staged, $target, $backup) }
                else { [IO.File]::Move($staged, $target) }
            } finally {
                foreach ($path in $staged, $backup) {
                    if (Test-Path -LiteralPath $path -PathType Leaf) { Remove-Item -LiteralPath $path -Force }
                }
            }
        }
        Write-Host "Updated Windows bridge modules in: $dir"
    }
    . (Join-Path $PSScriptRoot 'environment.ps1')
    Sync-CockpitDesktopLauncher
    return
}
foreach ($name in $bundle) {
    if ($name -eq 'codex-remote-launcher.exe') { continue }
    if (!(Test-Path -LiteralPath (Join-Path $PSScriptRoot $name) -PathType Leaf)) { throw "The Windows release is missing $name." }
}
$cpu = if ($env:PROCESSOR_ARCHITEW6432) { $env:PROCESSOR_ARCHITEW6432 } else { $env:PROCESSOR_ARCHITECTURE }
$architecture = if ($cpu -eq 'ARM64') { 'arm64' } else { 'x64' }
$launcher = Join-Path $PSScriptRoot "$architecture/codex-remote-launcher.exe"
if (!(Test-Path -LiteralPath $launcher -PathType Leaf)) { $launcher = Join-Path $PSScriptRoot 'codex-remote-launcher.exe' }
if (!(Test-Path -LiteralPath $launcher -PathType Leaf)) { throw 'The Windows release is missing the launcher.' }
$node = if ($NodePath) { Get-Command $NodePath -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1 }
        else { Get-Command node.exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1 }
if (!$node) { throw 'Install Node.js 22 or later before enabling this bridge.' }
$nodeVersion = & $node.Source '--version'
if ($LASTEXITCODE -or $nodeVersion -notmatch '^v([0-9]+)\.' -or [int]$Matches[1] -lt 22) { throw 'The bridge requires Node.js 22 or later.' }
$pairing = [IO.File]::ReadAllText((Resolve-Path -LiteralPath $ConfigFile).Path) | ConvertFrom-Json
if ($pairing.token -isnot [string] -or $pairing.token.Length -lt 24 -or $pairing.token.Length -gt 256 -or $pairing.token -match '\s') { throw 'The desktop relay credential is invalid.' }
try {
    $keyBytes = [Convert]::FromBase64String($pairing.key)
    if ($keyBytes.Length -ne 32) { throw 'The encryption key is invalid.' }
    if ($pairing.relayUrl -isnot [string]) { throw 'Invalid URL' }
    $validatePairing = @'
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { pathToFileURL } from 'node:url';
const folder = dirname(process.argv[1]);
const settings = JSON.parse(Buffer.from(readFileSync(0, 'utf8').trim(), 'base64').toString('utf8'));
try {
  const { serviceUrl } = await import(pathToFileURL(join(folder, 'protocol.mjs')));
  const primary = serviceUrl(settings.relayUrl);
  if (settings.fallbackRelayUrl !== undefined) {
    const fallback = serviceUrl(settings.fallbackRelayUrl);
    if (primary.protocol !== 'ws:' || fallback.protocol !== 'wss:') throw new Error('Expected LAN primary and WSS fallback');
  }
} catch { process.exit(1); }
try {
  const { validateWorkspaceRoots } = await import(pathToFileURL(join(folder, 'workspace.mjs')));
  validateWorkspaceRoots(settings.workspaceRoots);
} catch { process.exitCode = 2; }
'@
    $validatedFields = @{relayUrl = $pairing.relayUrl}
    $hasFallback = $null -ne $pairing.PSObject.Properties['fallbackRelayUrl']
    if ($hasFallback) { $validatedFields.fallbackRelayUrl = $pairing.fallbackRelayUrl }
    $hasCodexPath = $null -ne $pairing.PSObject.Properties['codexPath']
    if ($hasCodexPath -and ($pairing.codexPath -isnot [string] -or ![IO.Path]::IsPathRooted($pairing.codexPath) -or
        !(Test-Path -LiteralPath $pairing.codexPath -PathType Leaf) -or $pairing.codexPath -notmatch '\.exe$' -or
        [IO.Path]::GetFileName($pairing.codexPath) -eq 'codex-remote-launcher.exe')) { throw 'Invalid Codex executable path' }
    $hasWorkspaceRoots = $null -ne $pairing.PSObject.Properties['workspaceRoots']
    if ($hasWorkspaceRoots) { $validatedFields.workspaceRoots = $pairing.workspaceRoots }
    $encodedFields = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes(($validatedFields | ConvertTo-Json -Compress -Depth 3)))
    $encodedFields | & $node.Source '--input-type=module' '--eval' $validatePairing (Join-Path $PSScriptRoot 'protocol.mjs')
    $validationResult = $LASTEXITCODE
} catch { throw 'Check the relay URL and end-to-end encryption key in the local desktop pairing file.' }
finally { if ($keyBytes) { [Array]::Clear($keyBytes, 0, $keyBytes.Length) } }
if ($validationResult -eq 2) { throw 'workspaceRoots must be an array of absolute directories on local drives.' }
if ($validationResult -ne 0) { throw 'Check the relay URL and end-to-end encryption key in the local desktop pairing file.' }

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
    foreach ($name in $bundle) {
        $source = if ($name -eq 'codex-remote-launcher.exe') { $launcher } else { Join-Path $PSScriptRoot $name }
        $target = Join-Path $destination $name
        if ($name -eq 'codex-remote-launcher.exe' -and (Test-Path -LiteralPath $target) -and
            (Get-FileHash -LiteralPath $target).Hash -eq (Get-FileHash -LiteralPath $source).Hash) { continue }
        Copy-Item -LiteralPath $source -Destination $target -Force
    }
}
$settings = @{relayUrl = $pairing.relayUrl; token = $pairing.token; key = $pairing.key}
if ($pairing.lanMode -is [bool] -and $pairing.lanMode) { $settings.lanMode = $true }
if ($hasWorkspaceRoots) { $settings.workspaceRoots = $pairing.workspaceRoots }
if ($hasFallback) { $settings.fallbackRelayUrl = $pairing.fallbackRelayUrl }
if ($hasCodexPath) { $settings.codexPath = $pairing.codexPath }
if ($ChainPrevious) { $settings.chainPrevious = $previous }
[IO.File]::WriteAllText((Join-Path $destination 'desktop-pairing.json'), ($settings | ConvertTo-Json -Compress))
[IO.File]::WriteAllText((Join-Path $destination 'runtime.json'), (@{nodePath = $node.Source} | ConvertTo-Json -Compress))
[IO.File]::WriteAllText($restore, (@{previous = $previous} | ConvertTo-Json -Compress))
if ($active -ne $release) {
    . (Join-Path $destination 'environment.ps1')
    Set-BridgeEnvironment $release
}
. (Join-Path $destination 'environment.ps1')
Sync-CockpitDesktopLauncher
Write-Output 'Windows bridge installed. Quit the existing Codex window completely and reopen it from its usual Windows shortcut.'
