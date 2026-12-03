[CmdletBinding()]
param(
    [ValidateSet("release", "debug")]
    [string]$BuildType = "release",

    [string[]]$Combinations = @(
        "desktop",
        "desktop,systemui",
        "desktop,tv",
        "all"
    ),

    [string]$OutputDir = "build/packages",
    [string]$AppId = "",
    [string]$SharedUserId = $null,
    [string]$VersionName = "",
    [int]$VersionCode = 0
)

$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent $PSScriptRoot
Push-Location $repoRoot

# Gradle 9.5+ requires JVM 17+. If current JAVA_HOME/java is older, auto-pick Android Studio JBR.
function Ensure-Jdk17Plus {
    $javaExe = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
        Join-Path $env:JAVA_HOME "bin\java.exe"
    } else {
        "java"
    }
    $major = 0
    try {
        $verLine = (& $javaExe -version 2>&1 | Select-Object -First 1) -as [string]
        $m = [regex]::Match($verLine, '"(\d+)')
        if ($m.Success) { $major = [int]$m.Groups[1].Value }
    } catch { }
    if ($major -ge 17) { return }

    $jbrCandidates = @(
        "C:\Program Files\Android\Android Studio\jbr",
        (Join-Path $env:LOCALAPPDATA "Programs\Android Studio\jbr")
    )
    foreach ($cand in $jbrCandidates) {
        if (Test-Path (Join-Path $cand "bin\java.exe")) {
            $env:JAVA_HOME = $cand
            $env:Path = (Join-Path $cand "bin") + ";" + $env:Path
            Write-Host "Using JDK at $cand (Gradle requires JVM 17+)" -ForegroundColor Yellow
            return
        }
    }
}
Ensure-Jdk17Plus

try {
    # Read default versionName from app/build.gradle.kts unless overridden
    $buildGradleText = [IO.File]::ReadAllText((Join-Path $repoRoot "app\build.gradle.kts"))
    $verMatch = [regex]::Match($buildGradleText, 'appVersionName\s*=.*?:\s*"([^"]+)"')
    if (-not $verMatch.Success) {
        $verMatch = [regex]::Match($buildGradleText, 'versionName\s*=\s*"([^"]+)"')
    }
    $versionName = if (-not [string]::IsNullOrWhiteSpace($VersionName)) {
        $VersionName.Trim()
    } elseif ($verMatch.Success) {
        $verMatch.Groups[1].Value
    } else {
        "0.1.0"
    }

    $outPath = if ([IO.Path]::IsPathRooted($OutputDir)) { $OutputDir } else { Join-Path $repoRoot $OutputDir }
    New-Item -ItemType Directory -Force -Path $outPath | Out-Null

    $taskName = if ($BuildType -eq "release") { ":app:assembleRelease" } else { ":app:assembleDebug" }
    $apkSourceDir = Join-Path $repoRoot "app\build\outputs\apk\$BuildType"

    function Resolve-ModuleTag([string]$raw) {
        $tokens = $raw -split '[,\+\s]+' | ForEach-Object { $_.Trim().ToLowerInvariant() } | Where-Object { $_ }
        $hasSys = $false
        $hasTv = $false
        foreach ($t in $tokens) {
            switch ($t) {
                "all"      { $hasSys = $true; $hasTv = $true }
                "full"     { $hasSys = $true; $hasTv = $true }
                "desktop"  { }
                "base"     { }
                "systemui" { $hasSys = $true }
                "tv"       { $hasTv = $true }
                default    { throw "Unknown module token '$t' in combination '$raw'. Supported: all, full, desktop, base, systemui, tv" }
            }
        }
        if ($hasSys -and $hasTv) {
            return "full"
        }
        $parts = [System.Collections.Generic.List[string]]::new()
        $parts.Add("desktop")
        if ($hasSys) { $parts.Add("systemui") }
        if ($hasTv) { $parts.Add("tv") }
        return ($parts -join "-")
    }

    $results = [System.Collections.Generic.List[pscustomobject]]::new()

    foreach ($combo in $Combinations) {
        $tag = Resolve-ModuleTag $combo
        Write-Host ""
        Write-Host "============================================================" -ForegroundColor Cyan
        Write-Host "Building [$tag] (-Pmodules=$combo, $BuildType)" -ForegroundColor Cyan
        Write-Host "============================================================" -ForegroundColor Cyan

        $gradleArgs = @($taskName, "-Pmodules=$combo")
        if (-not [string]::IsNullOrWhiteSpace($AppId)) {
            $gradleArgs += "-PappId=$AppId"
        }
        if ($PSBoundParameters.ContainsKey("SharedUserId")) {
            $gradleArgs += "-PsharedUserId=$SharedUserId"
        }
        if (-not [string]::IsNullOrWhiteSpace($VersionName)) {
            $gradleArgs += "-PversionName=$($VersionName.Trim())"
        }
        if ($VersionCode -gt 0) {
            $gradleArgs += "-PversionCode=$VersionCode"
        }

        $sw = [Diagnostics.Stopwatch]::StartNew()
        & (Join-Path $repoRoot "gradlew.bat") @gradleArgs
        if ($LASTEXITCODE -ne 0) {
            throw "Gradle build failed for -Pmodules=$combo (exit code $LASTEXITCODE)"
        }
        $sw.Stop()

        $apkCandidates = @(
            (Join-Path $apkSourceDir "app-$BuildType.apk"),
            (Join-Path $apkSourceDir "app-$BuildType-unsigned.apk")
        )
        $srcApk = $apkCandidates | Where-Object { Test-Path $_ } | Select-Object -First 1
        if (-not $srcApk) {
            $srcApk = Get-ChildItem -Path $apkSourceDir -Filter "*.apk" | Sort-Object LastWriteTime -Descending | Select-Object -First 1 -ExpandProperty FullName
        }
        if (-not $srcApk -or -not (Test-Path $srcApk)) {
            throw "No APK found in $apkSourceDir after building $combo"
        }

        $suffix = if ($srcApk -like "*-unsigned.apk") { "$BuildType-unsigned" } else { $BuildType }
        $destName = "CarDeck-v$versionName-$tag-$suffix.apk"
        $destApk = Join-Path $outPath $destName
        Copy-Item -Force $srcApk $destApk

        $sizeMb = [Math]::Round(((Get-Item $destApk).Length / 1MB), 2)
        $results.Add([pscustomobject]@{
            Modules = $combo
            Tag     = $tag
            SizeMB  = $sizeMb
            Seconds = [Math]::Round($sw.Elapsed.TotalSeconds, 1)
            Output  = $destName
        })
    }

    Write-Host ""
    Write-Host "Build Summary ($outPath):" -ForegroundColor Green
    $results | Format-Table -AutoSize
} finally {
    Pop-Location
}
