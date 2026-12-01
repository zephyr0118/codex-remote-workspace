param(
    [string]$AndroidSdk = $env:ANDROID_HOME,
    [string]$GradleLauncher,
    [switch]$Online,
    [string]$PreviousApk
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$installedTools = Join-Path $env:USERPROFILE '.t3\android-sidebar-build'
$localSdk = Join-Path $installedTools 'sdk'
$localGradle = Join-Path $installedTools 'gradle-dist\gradle-9.4.1\bin\gradle.bat'
if (!$AndroidSdk) { $AndroidSdk = $localSdk }
if (!(Test-Path -LiteralPath $AndroidSdk -PathType Container)) { throw 'Set ANDROID_HOME to the Android SDK.' }
if (!$GradleLauncher) {
    $wrapper = Join-Path $root 'gradlew.bat'
    if (Test-Path -LiteralPath $wrapper -PathType Leaf) { $GradleLauncher = $wrapper }
    elseif (Test-Path -LiteralPath $localGradle -PathType Leaf) { $GradleLauncher = $localGradle }
    else { $GradleLauncher = (Get-Command gradle.bat -ErrorAction Stop).Source }
}
$env:ANDROID_HOME = (Resolve-Path -LiteralPath $AndroidSdk).Path
if (!$env:JAVA_HOME) {
    $cachedJdk = Join-Path $installedTools 'jdk-23'
    if (Test-Path -LiteralPath $cachedJdk -PathType Container) { $env:JAVA_HOME = $cachedJdk }
}
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { (Get-Command java.exe).Source }
$keytool = Join-Path (Split-Path $java) 'keytool.exe'
$buildTools = Join-Path $env:ANDROID_HOME 'build-tools\37.0.0'
$signer = Join-Path $buildTools 'lib\apksigner.jar'
$align = Join-Path $buildTools 'zipalign.exe'
$aapt = Join-Path $buildTools 'aapt2.exe'
foreach ($tool in @($java, $keytool, $signer, $align, $aapt)) {
    if (!(Test-Path -LiteralPath $tool -PathType Leaf)) { throw "Missing build tool: $tool" }
}

function Get-ApkSignerDigest([string]$Path) {
    $report = & $java -jar $signer verify --print-certs $Path
    if ($LASTEXITCODE -ne 0) { throw "APK signature failed verification: $Path" }
    $digests = @($report | Select-String 'certificate SHA-256 digest:\s*([a-fA-F0-9]{64})\s*$')
    if ($digests.Count -ne 1) { throw "Expected one signing certificate: $Path" }
    return $digests[0].Matches[0].Groups[1].Value
}

$gradleArguments = @('--no-daemon', '--console=plain', ':app:assembleRelease')
if (!$Online) { $gradleArguments = @('--offline') + $gradleArguments }
if ($PreviousApk) {
    $previousApkPath = (Resolve-Path -LiteralPath $PreviousApk).Path
    $previousMetadata = & $aapt dump badging $previousApkPath
    if ($LASTEXITCODE -ne 0 -or !($previousMetadata | Select-String "^package: name='local\.codex\.remote\.debug' versionCode='\d+'")) {
        throw 'Previous APK must belong to the existing local.codex.remote.debug installation.'
    }
    $previousVersion = [long]($previousMetadata | Select-String "^package:.* versionCode='(\d+)'" | Select-Object -First 1).Matches[0].Groups[1].Value
    $previousDigest = Get-ApkSignerDigest $previousApkPath
    $legacyKey = Join-Path $env:USERPROFILE '.android\debug.keystore'
    if (!(Test-Path -LiteralPath $legacyKey -PathType Leaf)) {
        throw "Restore the keystore used to sign the previous APK: $legacyKey"
    }
    $gradleArguments = @('-PcodexRemoteLegacyUpgrade') + $gradleArguments
}
$selectedGradle = (Resolve-Path -LiteralPath $GradleLauncher).Path
if ((Test-Path -LiteralPath $localGradle) -and $selectedGradle -eq (Resolve-Path -LiteralPath $localGradle).Path) {
    $mirror = Join-Path $installedTools 'maven-mirrors.init.gradle'
    if (Test-Path -LiteralPath $mirror -PathType Leaf) {
        $env:T3_ANDROID_BUILD_CACHE = $installedTools
        if (!$env:GRADLE_USER_HOME -and (Test-Path -LiteralPath 'C:\tg')) { $env:GRADLE_USER_HOME = 'C:\tg' }
        $gradleArguments = @('-I', $mirror) + $gradleArguments
    }
}
$keyDir = Join-Path $env:LOCALAPPDATA 'CodexRemote\signing'
$temp = if (Test-Path -LiteralPath 'C:\tg' -PathType Container) {
    'C:\tg\remote-android-tmp'
} else {
    Join-Path $env:LOCALAPPDATA 'CodexRemote\android-temp'
}
[void](New-Item -ItemType Directory -Path $temp -Force)
$env:TEMP = $temp
$env:TMP = $temp
$tempJavaOption = if ($temp.Contains(' ')) { ('-Djava.io.tmpdir="{0}"' -f $temp) } else { "-Djava.io.tmpdir=$temp" }
$env:JAVA_TOOL_OPTIONS = "$env:JAVA_TOOL_OPTIONS $tempJavaOption".Trim()

Push-Location -LiteralPath $root
try {
    & $selectedGradle @gradleArguments
    if ($LASTEXITCODE -ne 0) { throw 'Android release compilation failed.' }
} finally { Pop-Location }

$original = Join-Path $root 'app\build\outputs\apk\release\app-release-unsigned.apk'
if (!(Test-Path -LiteralPath $original -PathType Leaf)) { throw 'Gradle did not produce an unsigned release APK.' }
$alignedName = if ($PreviousApk) { 'codex-remote-upgrade-aligned.apk' } else { 'codex-remote-release-aligned.apk' }
$aligned = Join-Path $temp $alignedName
& $align -f -P 16 4 $original $aligned
if ($LASTEXITCODE -ne 0) { throw 'APK alignment failed.' }

$artifacts = Join-Path $root 'artifacts'
if ($PreviousApk) {
    $candidate = Join-Path $temp ('codex-remote-upgrade-' + [guid]::NewGuid().ToString('N') + '.apk')
    try {
        & $java -jar $signer sign --ks $legacyKey --ks-key-alias androiddebugkey --ks-pass pass:android --v4-signing-enabled false --out $candidate $aligned
        if ($LASTEXITCODE -ne 0) { throw 'Could not sign the upgrade APK with the previous installation key.' }
        if ((Get-ApkSignerDigest $candidate) -ne $previousDigest) {
            throw 'The APK signing certificate differs from the previous installation.'
        }
        & $align -c -P 16 4 $candidate
        if ($LASTEXITCODE -ne 0) { throw 'APK alignment did not verify.' }
        $metadata = & $aapt dump badging $candidate
        $packageLine = $metadata | Select-String "^package: name='local\.codex\.remote\.debug' versionCode='(\d+)'"
        if ($LASTEXITCODE -ne 0 -or !$packageLine -or ($metadata | Select-String '^application-debuggable')) {
            throw 'The upgrade APK must use the previous application ID and a non-debuggable release build.'
        }
        if ([long]$packageLine.Matches[0].Groups[1].Value -le $previousVersion) {
            throw 'The upgrade APK version code must be greater than the previous APK version code.'
        }
        [void](New-Item -ItemType Directory -Path $artifacts -Force)
        $apk = Join-Path $artifacts 'codex-remote-android-in-place-upgrade.apk'
        Move-Item -LiteralPath $candidate -Destination $apk -Force
        $metadata | Select-String '^package:|^sdkVersion:|^targetSdkVersion:|^application-label:'
        "Signing certificate SHA-256: $previousDigest"
        Get-FileHash -LiteralPath $apk -Algorithm SHA256 | Format-List
        Get-Item -LiteralPath $apk | Select-Object FullName,Length | Format-List
    } finally {
        if (Test-Path -LiteralPath $candidate -PathType Leaf) { Remove-Item -LiteralPath $candidate }
    }
    return
}

[void](New-Item -ItemType Directory -Path $keyDir -Force)
Add-Type -AssemblyName System.Security
$keystore = Join-Path $keyDir 'release.p12'
$credential = Join-Path $keyDir 'release-password.dpapi'
$scope = [Security.Cryptography.DataProtectionScope]::CurrentUser
if ((Test-Path -LiteralPath $keystore) -and !(Test-Path -LiteralPath $credential)) {
    throw 'The existing signing key password file is missing. Preserve the original key to ship updates.'
}
if (Test-Path -LiteralPath $credential) {
    $bytes = [Security.Cryptography.ProtectedData]::Unprotect([IO.File]::ReadAllBytes($credential), $null, $scope)
} else {
    $rngBytes = New-Object byte[] 32
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($rngBytes) } finally { $rng.Dispose() }
    $bytes = [Text.Encoding]::UTF8.GetBytes([Convert]::ToBase64String($rngBytes))
    [IO.File]::WriteAllBytes($credential, [Security.Cryptography.ProtectedData]::Protect($bytes, $null, $scope))
}
$env:CODEX_REMOTE_APK_STORE_PASS = [Text.Encoding]::UTF8.GetString($bytes)
try {
    if (!(Test-Path -LiteralPath $keystore)) {
        & $keytool -genkeypair -alias codex-remote-release -keystore $keystore -storetype PKCS12 -storepass:env CODEX_REMOTE_APK_STORE_PASS -keyalg RSA -keysize 3072 -validity 7300 -dname 'CN=Remote Workspace Android Release'
        if ($LASTEXITCODE -ne 0) { throw 'Could not generate the Android release signing key.' }
    }
    [void](New-Item -ItemType Directory -Path $artifacts -Force)
    $apk = Join-Path $artifacts 'codex-remote-android.apk'
    & $java -jar $signer sign --ks $keystore --ks-key-alias codex-remote-release --ks-pass env:CODEX_REMOTE_APK_STORE_PASS --out $apk $aligned
    if ($LASTEXITCODE -ne 0) { throw 'Android release signing failed.' }
    & $java -jar $signer verify --verbose --print-certs $apk
    if ($LASTEXITCODE -ne 0) { throw 'Android release signature did not verify.' }
    & $align -c -P 16 4 $apk
    if ($LASTEXITCODE -ne 0) { throw 'Android release alignment did not verify.' }
    $metadata = & $aapt dump badging $apk
    if ($LASTEXITCODE -ne 0 -or !($metadata | Select-String "name='local.codex.remote'")) {
        throw 'Android release application ID did not verify.'
    }
    $metadata | Select-String '^package:|^sdkVersion:|^targetSdkVersion:|^application-label:'
    Get-FileHash -LiteralPath $apk -Algorithm SHA256 | Format-List
    Get-Item -LiteralPath $apk | Select-Object FullName,Length | Format-List
} finally {
    Remove-Item Env:CODEX_REMOTE_APK_STORE_PASS -ErrorAction SilentlyContinue
    [Array]::Clear($bytes, 0, $bytes.Length)
}
