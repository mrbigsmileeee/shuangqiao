param(
    [ValidateSet("test", "build", "verify", "release", "demo", "expb", "androidTest")]
    [string]$Task = "verify",
    [string]$TestFilter = ""
)

$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $PSScriptRoot
$envRoot = Join-Path $projectRoot "work\env"
$androidHome = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "I:\Android\sdk" }
$javaHome = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { "I:\Android\jdk\jdk-21.0.2" }
$gradleHome = if ($env:GRADLE_HOME) { $env:GRADLE_HOME } else { "I:\Android\gradle\gradle-9.8.0" }
$gradle = Join-Path $gradleHome "bin\gradle.bat"

$directories = @(
    $envRoot,
    (Join-Path $envRoot ".android"),
    (Join-Path $envRoot ".gradle"),
    (Join-Path $envRoot "tmp")
)
foreach ($directory in $directories) {
    New-Item -ItemType Directory -Force -Path $directory | Out-Null
}

$env:HOME = $envRoot
$env:USERPROFILE = $envRoot
$env:HOMEDRIVE = "I:"
$env:HOMEPATH = $envRoot.Substring(2)
$env:TMP = Join-Path $envRoot "tmp"
$env:TEMP = $env:TMP
$env:JAVA_HOME = $javaHome
$env:ANDROID_HOME = $androidHome
$env:ANDROID_SDK_ROOT = $androidHome
$env:ANDROID_USER_HOME = Join-Path $envRoot ".android"
$env:ANDROID_SDK_HOME = $envRoot
$env:GRADLE_USER_HOME = Join-Path $envRoot ".gradle"
$env:Path = @(
    (Join-Path $javaHome "bin"),
    (Join-Path $gradleHome "bin"),
    (Join-Path $androidHome "platform-tools"),
    "C:\Windows\System32",
    "C:\Windows"
) -join ";"

$gradleTasks = @(
    switch ($Task) {
        "test" { ':app:testDebugUnitTest' }
        "build" { ':app:assembleDebug' }
        "verify" { ':app:testDebugUnitTest'; ':app:lintDebug'; ':app:assembleDebug' }
        "release" { ':app:assembleRelease' }
        "demo" { ':app:assembleDemo' }
        "expb" { ':app:assembleExpb' }
        "androidTest" { ':app:assembleDebug'; ':app:assembleDebugAndroidTest' }
    }
)
$gradleArgs = @('-p', $projectRoot) + $gradleTasks + @('--warning-mode', 'none')
if ($TestFilter -ne "") {
    $gradleArgs += @('--tests', $TestFilter)
}

& $gradle @gradleArgs
exit $LASTEXITCODE

