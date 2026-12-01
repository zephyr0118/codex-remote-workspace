param(
    [string]$AndroidSdk = $env:ANDROID_HOME,
    [string]$GradleLauncher,
    [switch]$Online
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$requiredSigner = 'd621bdaf4f76692e51ea6eb1588ae7da66bf72a4eb6a6629dcdd1cbf66ad8745'
$keyDir = Join-Path $env:LOCALAPPDATA 'CodexRemote\signing'
$keystore = Join-Path $keyDir 'release.p12'
$credential = Join-Path $keyDir 'release-password.dpapi'
if (!(Test-Path -LiteralPath $keystore -PathType Leaf) -or !(Test-Path -LiteralPath $credential -PathType Leaf)) {
    throw "缺少正式发版所需的既有签名材料。请在已配置的 Windows 用户环境中运行，签名目录为 $keyDir"
}

$installedTools = Join-Path $env:USERPROFILE '.t3\android-sidebar-build'
$localSdk = Join-Path $installedTools 'sdk'
$localGradle = Join-Path $installedTools 'gradle-dist\gradle-9.4.1\bin\gradle.bat'
if (!$AndroidSdk) { $AndroidSdk = $localSdk }
if (!(Test-Path -LiteralPath $AndroidSdk -PathType Container)) { throw '请把 ANDROID_HOME 指向 Android SDK。' }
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
$buildTools = Join-Path $env:ANDROID_HOME 'build-tools\37.0.0'
$signer = Join-Path $buildTools 'lib\apksigner.jar'
$align = Join-Path $buildTools 'zipalign.exe'
$aapt = Join-Path $buildTools 'aapt2.exe'
foreach ($tool in @($java, $signer, $align, $aapt)) {
    if (!(Test-Path -LiteralPath $tool -PathType Leaf)) { throw "缺少构建工具 $tool" }
}

$gradleArguments = @('--no-daemon', '--console=plain', ':app:assembleRelease')
if (!$Online) { $gradleArguments = @('--offline') + $gradleArguments }
$selectedGradle = (Resolve-Path -LiteralPath $GradleLauncher).Path
if ((Test-Path -LiteralPath $localGradle) -and $selectedGradle -eq (Resolve-Path -LiteralPath $localGradle).Path) {
    $mirror = Join-Path $installedTools 'maven-mirrors.init.gradle'
    if (Test-Path -LiteralPath $mirror -PathType Leaf) {
        $env:T3_ANDROID_BUILD_CACHE = $installedTools
        if (!$env:GRADLE_USER_HOME -and (Test-Path -LiteralPath 'C:\tg')) { $env:GRADLE_USER_HOME = 'C:\tg' }
        $gradleArguments = @('-I', $mirror) + $gradleArguments
    }
}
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
    if ($LASTEXITCODE -ne 0) { throw 'Android Release 构建失败。' }
} finally { Pop-Location }

$original = Join-Path $root 'app\build\outputs\apk\release\app-release-unsigned.apk'
$artifacts = Join-Path $root 'artifacts'
[void](New-Item -ItemType Directory -Path $artifacts -Force)
$stem = 'codex-remote-' + [guid]::NewGuid().ToString('N')
$aligned = Join-Path $temp "$stem-aligned.apk"
$candidate = Join-Path $artifacts "$stem.apk"
$bytes = $null
try {
    & $align -P 16 4 $original $aligned
    if ($LASTEXITCODE -ne 0) { throw 'APK 对齐失败。' }

    Add-Type -AssemblyName System.Security
    $scope = [Security.Cryptography.DataProtectionScope]::CurrentUser
    $bytes = [Security.Cryptography.ProtectedData]::Unprotect([IO.File]::ReadAllBytes($credential), $null, $scope)
    $env:CODEX_REMOTE_APK_STORE_PASS = [Text.Encoding]::UTF8.GetString($bytes)
    & $java -jar $signer sign --ks $keystore --ks-key-alias codex-remote-release --ks-pass env:CODEX_REMOTE_APK_STORE_PASS --v4-signing-enabled false --out $candidate $aligned
    if ($LASTEXITCODE -ne 0) { throw 'Android APK 签名失败。' }
    Remove-Item Env:CODEX_REMOTE_APK_STORE_PASS

    $report = & $java -jar $signer verify --verbose --print-certs $candidate
    $verifyExit = $LASTEXITCODE
    $digests = @($report | Select-String 'certificate SHA-256 digest:\s*([a-fA-F0-9]{64})\s*$')
    if ($verifyExit -ne 0 -or $digests.Count -ne 1 -or $digests[0].Matches[0].Groups[1].Value -ne $requiredSigner) {
        throw 'APK 签名证书不符合 AGENTS.md 的正式发版指纹。'
    }
    & $align -c -P 16 4 $candidate
    if ($LASTEXITCODE -ne 0) { throw 'APK 对齐校验失败。' }
    $metadata = & $aapt dump badging $candidate
    if ($LASTEXITCODE -ne 0 -or !($metadata | Select-String "^package: name='local\.codex\.remote' ") -or
        !($metadata | Select-String "^application-label:'远程工作台'$") -or ($metadata | Select-String '^application-debuggable')) {
        throw 'APK 应用标识或 Release 构建标记校验失败。'
    }

    $apk = Join-Path $artifacts 'codex-remote-android.apk'
    Move-Item -LiteralPath $candidate -Destination $apk -Force
    $report
    $metadata | Select-String '^package:|^sdkVersion:|^targetSdkVersion:|^application-label:'
    Get-FileHash -LiteralPath $apk -Algorithm SHA256 | Format-List
    Get-Item -LiteralPath $apk | Select-Object FullName,Length | Format-List
} finally {
    Remove-Item Env:CODEX_REMOTE_APK_STORE_PASS -ErrorAction SilentlyContinue
    if ($null -ne $bytes) { [Array]::Clear($bytes, 0, $bytes.Length) }
    if (Test-Path -LiteralPath $aligned -PathType Leaf) { Remove-Item -LiteralPath $aligned }
    if (Test-Path -LiteralPath $candidate -PathType Leaf) { Remove-Item -LiteralPath $candidate }
}
