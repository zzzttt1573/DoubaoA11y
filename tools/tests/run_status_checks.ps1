param(
    [Parameter(Mandatory=$true)][string]$SdkRoot,
    [string]$JdkRoot=$env:JAVA_HOME,
    [string]$GradleCache=$(if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $env:USERPROFILE '.gradle' })
)
$ErrorActionPreference = 'Stop'
$root = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
$classes = Join-Path $root 'app/build/tmp/kotlin-classes/release'
if (!(Test-Path "$classes/io/github/doubaoa11y/ui/HomeStatusPolicy.class")) { throw 'Run assembleRelease first' }
$cache = Join-Path $GradleCache 'caches/modules-2/files-2.1'
$stdlib = Get-ChildItem "$cache/org.jetbrains.kotlin/kotlin-stdlib/2.0.21" -Recurse -Filter 'kotlin-stdlib-2.0.21.jar' |
    Select-Object -First 1 -ExpandProperty FullName
$xposed = Get-ChildItem "$cache/de.robv.android.xposed/api/82" -Recurse -Filter 'api-82.jar' |
    Select-Object -First 1 -ExpandProperty FullName
$classpath = "$classes;$stdlib;$SdkRoot/platforms/android-35/android.jar;$xposed"
$out = (New-Item -ItemType Directory -Force -Path (Join-Path $root 'build/status-checks')).FullName
& "$JdkRoot/bin/javac.exe" --release 17 -encoding UTF-8 -cp $classpath -d $out "$PSScriptRoot/HomeStatusCheck.java" "$PSScriptRoot/Batch3Check.java" "$PSScriptRoot/LayoutPresetCheck.java" "$PSScriptRoot/SponsorPromptCheck.java"
if ($LASTEXITCODE -ne 0) { throw 'Could not compile status checks' }
foreach ($test in 'HomeStatusCheck', 'Batch3Check', 'LayoutPresetCheck', 'SponsorPromptCheck') {
    & "$JdkRoot/bin/java.exe" -cp "$out;$classpath" $test
    if ($LASTEXITCODE -ne 0) { throw "$test failed" }
}
