# Builds systemui/libs/framework-hiddenapi-stub.jar from systemui/hiddenapi.
#
# The jar is compileOnly: it only teaches the compiler the shape of hidden framework classes
# (android.view.InputChannel / android.view.InputEventReceiver). It is never packaged, so the
# DeviceAtRuntime resolves the real boot-classpath classes.
#
# Re-run after editing anything under systemui/hiddenapi.
$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $PSScriptRoot          # ...\systemui
$out = Join-Path $root "build\hiddenapi-stub"
$jar = Join-Path $root "libs\framework-hiddenapi-stub.jar"

if (-not $env:JAVA_HOME) {
    $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
}
$javac = Join-Path $env:JAVA_HOME "bin\javac.exe"
$jarTool = Join-Path $env:JAVA_HOME "bin\jar.exe"

if (Test-Path $out) { Remove-Item -LiteralPath $out -Recurse -Force }
New-Item -ItemType Directory -Path $out -Force | Out-Null
New-Item -ItemType Directory -Path (Split-Path -Parent $jar) -Force | Out-Null

$sources = Get-ChildItem (Join-Path $PSScriptRoot "android") -Recurse -Filter *.java |
    Select-Object -ExpandProperty FullName

# -classpath android.jar so the stubs see InputEvent / Looper and friends.
$sdkRoot = $env:ANDROID_SDK_ROOT
if (-not $sdkRoot) { $sdkRoot = $env:ANDROID_HOME }
if (-not $sdkRoot) {
    $localProps = Join-Path (Split-Path -Parent $root) "local.properties"
    if (Test-Path $localProps) {
        $line = Get-Content $localProps | Where-Object { $_ -match '^sdk\.dir=' } | Select-Object -First 1
        if ($line) {
            $sdkRoot = ($line -replace '^sdk\.dir=', '') -replace '\\:', ':' -replace '\\\\', '\'
        }
    }
}
if (-not $sdkRoot -or -not (Test-Path $sdkRoot)) {
    throw "Android SDK not found. Set ANDROID_SDK_ROOT/ANDROID_HOME or configure local.properties."
}
$androidJar = Get-ChildItem (Join-Path $sdkRoot "platforms") -Directory |
    Where-Object { Test-Path (Join-Path $_.FullName "android.jar") } |
    Sort-Object Name -Descending |
    Select-Object -First 1 |
    ForEach-Object { Join-Path $_.FullName "android.jar" }

& $javac --release 11 -encoding UTF-8 -nowarn -classpath $androidJar -d $out $sources
& $jarTool cf $jar -C $out .
Write-Output "stub jar -> $jar"
