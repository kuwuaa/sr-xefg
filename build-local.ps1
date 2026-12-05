param(
    [switch]$Offline,
    [switch]$RequireNatives,
    [switch]$BundleLocalRuntimes,
    [string]$JavaHome,
    [string]$Gradle
)
$ErrorActionPreference = 'Stop'

function Test-Jdk17([string]$Path) {
    if (-not $Path -or -not (Test-Path -LiteralPath (Join-Path $Path 'bin/javac.exe') -PathType Leaf)) {
        return $false
    }
    $release = Join-Path $Path 'release'
    return (Test-Path -LiteralPath $release -PathType Leaf) -and
        (Select-String -LiteralPath $release -Pattern '^JAVA_VERSION="17(?:\.|")' -Quiet)
}

if (-not $JavaHome) {
    if (Test-Jdk17 $env:JAVA_HOME) { $JavaHome = $env:JAVA_HOME }
    else {
        foreach ($vendor in @('Java', 'Eclipse Adoptium', 'Microsoft')) {
            $jdkDir = Join-Path $env:ProgramFiles $vendor
            $JavaHome = Get-ChildItem -LiteralPath $jdkDir -Directory -ErrorAction SilentlyContinue |
                Where-Object { Test-Jdk17 $_.FullName } | Select-Object -First 1 -ExpandProperty FullName
            if ($JavaHome) { break }
        }
    }
}
if (-not (Test-Jdk17 $JavaHome)) { throw 'JDK 17 not found. Set JAVA_HOME or pass -JavaHome <JDK17 directory>.' }

if (-not $Gradle) {
    foreach ($gradleRoot in @($env:GRADLE_USER_HOME, (Join-Path ([Environment]::GetFolderPath('UserProfile')) '.gradle'))) {
        if (-not $gradleRoot) { continue }
        $dists = Join-Path $gradleRoot 'wrapper/dists'
        $Gradle = Get-ChildItem -LiteralPath $dists -Directory -Filter 'gradle-8.9-*' -ErrorAction SilentlyContinue |
            Get-ChildItem -File -Filter 'gradle.bat' -Recurse | Select-Object -First 1 -ExpandProperty FullName
        if ($Gradle) { break }
    }
    if (-not $Gradle) { $Gradle = (Get-Command gradle.bat -ErrorAction SilentlyContinue).Source }
}
if (-not $Gradle -or -not (Test-Path -LiteralPath $Gradle -PathType Leaf)) {
    throw 'Gradle 8.9 not found. Add Gradle to PATH or pass -Gradle <path to gradle.bat>.'
}
$JavaHome = (Resolve-Path -LiteralPath $JavaHome).Path
$Gradle = (Resolve-Path -LiteralPath $Gradle).Path
$oldJava = $env:JAVA_HOME
try {
    $env:JAVA_HOME = $JavaHome
    Push-Location -LiteralPath $PSScriptRoot
    try {
        $tasks = @('--console=plain', "-Dorg.gradle.java.installations.paths=$JavaHome", 'build', 'verifyCore', 'auditRuntime', 'verifyPublicJar')
        if ($RequireNatives) {
            $tasks += 'verifyNativesBundled'
        }
        if ($BundleLocalRuntimes) { $tasks += '-PbundleLocalRuntimes=true' }
        if ($Offline) {
            $tasks = @('-Dnet.minecraftforge.gradle.check.certs=false', '--offline') + $tasks
        }
        & $Gradle @tasks
        if ($LASTEXITCODE -ne 0) { throw "Gradle failed with exit code $LASTEXITCODE" }
    } finally {
        Pop-Location
    }
} finally {
    $env:JAVA_HOME = $oldJava
}
