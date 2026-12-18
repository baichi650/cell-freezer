# Shared toolchain environment for building the Freezer Android app.
#
# Dot-source it before running Gradle:
#   . .\android-app\tools\android-env.ps1
#
# The toolchain lives inside the repository, at `.toolchain/`, NOT in the system
# temp directory: this machine's %TEMP% gets cleaned periodically, which repeatedly
# destroyed the JDK/Gradle installs and broke otherwise-working build commands.
#
# Layout (all git-ignored, re-creatable from the zips in .toolchain/setup/):
#   .toolchain/jdk/         Zulu JDK 21
#   .toolchain/gradle/      Gradle 8.11.1
#   .toolchain/sdk/         Android SDK (platform 35 + 36, build-tools)
#   .toolchain/gradle-home/ Gradle user home (caches, wrapper dists)
#   .toolchain/android-user/ Android user home (avd, analytics)

$script:BuildRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..\.toolchain")).Path

$script:JdkHome = Join-Path $script:BuildRoot "jdk\zulu21.40.17-ca-jdk21.0.6-win_x64"
if (-not (Test-Path $script:JdkHome)) {
    $candidate = Get-ChildItem (Join-Path $script:BuildRoot "jdk") -Directory -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if ($candidate) { $script:JdkHome = $candidate.FullName }
}

$env:JAVA_HOME = $script:JdkHome
$env:ANDROID_HOME = Join-Path $script:BuildRoot "sdk"
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:ANDROID_USER_HOME = Join-Path $script:BuildRoot "android-user"
$env:GRADLE_USER_HOME = Join-Path $script:BuildRoot "gradle-home"

# The host-level proxy (127.0.0.1:17890) breaks TLS for the JDK, so strip every
# proxy variable instead of leaving them empty - an empty value makes
# sdkmanager throw MalformedURLException.
Remove-Item Env:HTTP_PROXY -ErrorAction SilentlyContinue
Remove-Item Env:HTTPS_PROXY -ErrorAction SilentlyContinue
Remove-Item Env:ALL_PROXY -ErrorAction SilentlyContinue
Remove-Item Env:http_proxy -ErrorAction SilentlyContinue
Remove-Item Env:https_proxy -ErrorAction SilentlyContinue
Remove-Item Env:all_proxy -ErrorAction SilentlyContinue
$env:NO_PROXY = "*"

$env:Path = "$env:JAVA_HOME\bin;$env:ANDROID_HOME\platform-tools;$env:Path"

$script:GradleBin = Join-Path $script:BuildRoot "gradle\gradle-8.11.1\bin\gradle.bat"
if (-not (Test-Path $script:GradleBin)) {
    $candidate = Get-ChildItem (Join-Path $script:BuildRoot "gradle") -Directory -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if ($candidate) {
        $script:GradleBin = Join-Path $candidate.FullName "bin\gradle.bat"
    }
}

$script:SdkManager = Join-Path $env:ANDROID_HOME "cmdline-tools\latest\bin\sdkmanager.bat"

function Get-GradleBin { $script:GradleBin }
function Get-SdkManager { $script:SdkManager }
function Get-BuildRoot { $script:BuildRoot }
