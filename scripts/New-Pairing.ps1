[CmdletBinding()]
param(
    [Parameter(Mandatory)][uri]$RelayUrl,
    [string]$Destination = (Join-Path $env:LOCALAPPDATA 'CodexRemotePairing')
)
$ErrorActionPreference = 'Stop'

function Test-LanOrigin([uri]$Origin) {
    $authority = [regex]::Match($Origin.OriginalString, '(?i)\A(?:http|ws)://([a-z0-9.-]+)(?::[0-9]+)?/?\z')
    if (!$authority.Success) { return $false }
    $endpointHost = $authority.Groups[1].Value.ToLowerInvariant()
    if ($endpointHost -cne $Origin.DnsSafeHost.ToLowerInvariant()) { return $false }
    if ($endpointHost.Length -le 253 -and $endpointHost -match '^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+local$') { return $true }
    if ($endpointHost -notmatch '^(?:0|[1-9][0-9]{0,2})(?:\.(?:0|[1-9][0-9]{0,2})){3}$') { return $false }
    [int[]]$octets = $endpointHost.Split('.')
    if ($octets | Where-Object { $_ -gt 255 }) { return $false }
    return $octets[0] -eq 10 -or ($octets[0] -eq 172 -and $octets[1] -ge 16 -and $octets[1] -le 31) -or
        ($octets[0] -eq 192 -and $octets[1] -eq 168) -or ($octets[0] -eq 100 -and $octets[1] -ge 64 -and $octets[1] -le 127)
}

if (!$RelayUrl.IsAbsoluteUri -or $RelayUrl.Scheme -notin 'https','wss','http','ws' -or
    $RelayUrl.UserInfo -or $RelayUrl.Query -or $RelayUrl.Fragment -or $RelayUrl.AbsolutePath -ne '/') {
    throw 'Use a relay origin with no credentials, path, query, or fragment.'
}
$lanMode = $RelayUrl.Scheme -in 'http','ws'
if ($lanMode -and !(Test-LanOrigin $RelayUrl)) {
    throw 'Public relay origins require HTTPS or WSS. HTTP and WS are reserved for LAN addresses.'
}
$Destination = [IO.Path]::GetFullPath($Destination)
if (Test-Path -LiteralPath $Destination) {
    throw 'Choose a new destination so existing pairing credentials remain available.'
}

function New-KeyBytes {
    $buffer = [byte[]]::new(32)
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($buffer) } finally { $rng.Dispose() }
    return ,$buffer
}

function New-Token {
    return [Convert]::ToBase64String((New-KeyBytes)).TrimEnd('=').Replace('+','-').Replace('/','_')
}

function Get-TokenHash([string]$Token) {
    $hash = [Security.Cryptography.SHA256]::Create()
    try {
        return [BitConverter]::ToString($hash.ComputeHash([Text.Encoding]::UTF8.GetBytes($Token))).Replace('-','').ToLowerInvariant()
    } finally {
        $hash.Dispose()
    }
}

$desktopToken = New-Token
$phoneToken = New-Token
$downloadToken = New-Token
$key = [Convert]::ToBase64String((New-KeyBytes))
$wsOrigin = [UriBuilder]::new($RelayUrl)
$wsOrigin.Scheme = if ($lanMode) { 'ws' } else { 'wss' }
if ($RelayUrl.IsDefaultPort) { $wsOrigin.Port = -1 }
$origin = $wsOrigin.Uri.GetLeftPart([UriPartial]::Authority)

$null = [IO.Directory]::CreateDirectory($Destination)
$userSid = [Security.Principal.WindowsIdentity]::GetCurrent().User
$acl = Get-Acl -LiteralPath $Destination
$acl.SetAccessRuleProtection($true, $false)
$fullControl = [Security.AccessControl.FileSystemAccessRule]::new(
    $userSid, 'FullControl', 'ContainerInherit,ObjectInherit', 'None', 'Allow'
)
$acl.AddAccessRule($fullControl)
Set-Acl -LiteralPath $Destination -AclObject $acl

$desktop = @{ relayUrl = $origin; token = $desktopToken; key = $key }
$phone = @{ url = $origin; token = $phoneToken; key = $key }
if ($lanMode) {
    $desktop['lanMode'] = $true
    $phone['lanMode'] = $true
}
$config = @(
    'DESKTOP_TOKEN_SHA256=' + (Get-TokenHash $desktopToken)
    'PHONE_TOKEN_SHA256=' + (Get-TokenHash $phoneToken)
    'DOWNLOAD_TOKEN_SHA256=' + (Get-TokenHash $downloadToken)
    if ($lanMode) { 'RELAY_REQUIRE_CHALLENGE=true' }
) -join [Environment]::NewLine
$download = "username=download`npassword=$downloadToken`n"
[IO.File]::WriteAllText((Join-Path $Destination 'pairing-desktop.json'), ($desktop | ConvertTo-Json -Compress))
[IO.File]::WriteAllText((Join-Path $Destination 'pairing-phone.json'), ($phone | ConvertTo-Json -Compress))
[IO.File]::WriteAllText((Join-Path $Destination 'relay.env'), $config + [Environment]::NewLine)
[IO.File]::WriteAllText((Join-Path $Destination 'download.txt'), $download)
Write-Output $Destination
