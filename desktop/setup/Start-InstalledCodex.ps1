$ErrorActionPreference = 'Stop'
$package = Get-AppxPackage -Name OpenAI.Codex | Where-Object PackageFamilyName -eq 'OpenAI.Codex_2p2nqsd0c76g0' | Select-Object -First 1
if (!$package) { throw 'Codex is not installed for this Windows user.' }
$app = (Get-AppxPackageManifest -Package $package.PackageFullName).Package.Applications.Application | Where-Object Id -eq 'App' | Select-Object -First 1
if (!$app.Executable) { throw 'Could not resolve the installed Codex desktop executable.' }
$program = Join-Path $package.InstallLocation $app.Executable
Start-Process -FilePath $program -WorkingDirectory (Split-Path -Parent $program)
