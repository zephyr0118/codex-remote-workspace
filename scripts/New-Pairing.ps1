[CmdletBinding()]
param(
    [Parameter(Mandatory)][uri]$RelayUrl,
    [string]$Destination = (Join-Path $env:LOCALAPPDATA 'CodexRemotePairing')
)
$ErrorActionPreference = 'Stop'
if (!$RelayUrl.IsAbsoluteUri -or $RelayUrl.Scheme -notin 'https','wss' -or
    $RelayUrl.UserInfo -or $RelayUrl.Query -or $RelayUrl.Fragment -or $RelayUrl.AbsolutePath -ne '/') {
    throw 'Use an HTTPS or WSS origin with no credentials, path, query, or fragment.'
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
$wssOrigin = [UriBuilder]::new($RelayUrl)
$wssOrigin.Scheme = 'wss'
if ($RelayUrl.IsDefaultPort) { $wssOrigin.Port = -1 }
$origin = $wssOrigin.Uri.GetLeftPart([UriPartial]::Authority)

$null = [IO.Directory]::CreateDirectory($Destination)
$userSid = [Security.Principal.WindowsIdentity]::GetCurrent().User
$acl = Get-Acl -LiteralPath $Destination
$acl.SetAccessRuleProtection($true, $false)
$fullControl = [Security.AccessControl.FileSystemAccessRule]::new(
    $userSid, 'FullControl', 'ContainerInherit,ObjectInherit', 'None', 'Allow'
)
$acl.AddAccessRule($fullControl)
Set-Acl -LiteralPath $Destination -AclObject $acl

$desktop = @{ relayUrl = $origin; token = $desktopToken; key = $key } | ConvertTo-Json -Compress
$phone = @{ url = $origin; token = $phoneToken; key = $key } | ConvertTo-Json -Compress
$config = @(
    'DESKTOP_TOKEN_SHA256=' + (Get-TokenHash $desktopToken)
    'PHONE_TOKEN_SHA256=' + (Get-TokenHash $phoneToken)
    'DOWNLOAD_TOKEN_SHA256=' + (Get-TokenHash $downloadToken)
) -join [Environment]::NewLine
$download = "username=download`npassword=$downloadToken`n"
[IO.File]::WriteAllText((Join-Path $Destination 'pairing-desktop.json'), $desktop)
[IO.File]::WriteAllText((Join-Path $Destination 'pairing-phone.json'), $phone)
[IO.File]::WriteAllText((Join-Path $Destination 'relay.env'), $config + [Environment]::NewLine)
[IO.File]::WriteAllText((Join-Path $Destination 'download.txt'), $download)
Write-Output $Destination
