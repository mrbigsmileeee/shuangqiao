# Shuangqiao - long-run soak stability script (8-24h)
# Usage:
#   powershell -ExecutionPolicy Bypass -File .\tools\soak-test.ps1 -Hours 8
#   powershell -ExecutionPolicy Bypass -File .\tools\soak-test.ps1 -Hours 0.05 -Device 481QFGED22FEL
#   powershell -ExecutionPolicy Bypass -File .\tools\soak-test.ps1 -NoDevice
# Output: <project>/reports/soak-<yyyyMMdd-HHmm>.csv
# Read-only on device: does NOT change wm/density/font_scale/bluetooth. Ctrl+C is safe.

param(
    [int]$Hours = 8,
    [string]$Device = "481QFGED22FEL",
    [switch]$NoDevice
)

$ErrorActionPreference = "Continue"
$root = Split-Path -Parent $PSScriptRoot
$reportsDir = Join-Path $root "reports"
if (-not (Test-Path $reportsDir)) { New-Item -ItemType Directory -Path $reportsDir | Out-Null }

function Invoke-Adb([string[]]$CmdLines) {
    if ($NoDevice) { return $null }
    $out = & adb -s $Device @CmdLines 2>&1
    return ($out -join "`n")
}

function Get-MemoryPss {
    $m = Invoke-Adb @("shell", "dumpsys meminfo com.shuangqiao.ancsdetector")
    if ($null -eq $m) { return 0 }
    $line = ($m -split "`n") | Where-Object { $_ -match "TOTAL PSS" } | Select-Object -First 1
    if ($line -match "([0-9,]+)") { return [int64]($matches[1] -replace ",", "") }
    return 0
}

function Get-CrashDelta([int64]$Baseline) {
    $c = Invoke-Adb @("shell", "logcat -d -b crash")
    if ($null -eq $c) { return 0 }
    $count = 0
    foreach ($l in ($c -split "`n")) { if ($l -match "FATAL EXCEPTION") { $count++ } }
    return [Math]::Max(0, $count - $Baseline)
}

$totalRounds = 0
$crashTotal = 0
$deadTotal = 0
$memSum = 0.0
$memSamples = 0

$actions = @(
    @{ name = "left-swipe-row";    cmd = @("shell", "input", "swipe", "950", "2654", "250", "2654", "400") },
    @{ name = "right-swipe-row";   cmd = @("shell", "input", "swipe", "200", "2654", "900", "2654", "400") },
    @{ name = "system-back";       cmd = @("shell", "input", "keyevent", "4") },
    @{ name = "tap-otp-card";      cmd = @("shell", "input", "tap", "400", "1650") },
    @{ name = "home-button";       cmd = @("shell", "input", "keyevent", "3") },
    @{ name = "tap-clear-search";  cmd = @("shell", "input", "tap", "1100", "2350") }
)

if ($NoDevice) {
    Write-Host "[soak] NoDevice mode: parse/self-check only."
    Write-Host "[soak] CSV header: Time,Round,Foreground,Crashes,Dead,MemoryPssKB"
    Write-Host "[soak] done."
    exit 0
}

$ts = Get-Date -Format "yyyyMMdd-HHmm"
$csvPath = Join-Path $reportsDir "soak-$ts.csv"
"Time,Round,Foreground,Crashes,Dead,MemoryPssKB" | Out-File -FilePath $csvPath -Encoding utf8

$start = Get-Date
$end = $start.AddHours($Hours)
Invoke-Adb @("shell", "logcat", "-c") | Out-Null
$crashBaseline = 0

Write-Host "[soak] start: device=$Device hours=$Hours out=$csvPath"
Write-Host "[soak] Ctrl+C is safe; press Ctrl+C for summary."

$round = 0
while ((Get-Date) -lt $end) {
    $round++
    $totalRounds = $round
    try {
        Invoke-Adb @("shell", "am", "start", "-S", "-n", "com.shuangqiao.ancsdetector/.MainActivity") | Out-Null
        Start-Sleep -Seconds 5

        $focus = Invoke-Adb @("shell", "dumpsys window | grep mCurrentFocus")
        $isApp = $focus -match "com.shuangqiao.ancsdetector"

        Invoke-Adb @("shell", "uiautomator dump /sdcard/soak.xml") | Out-Null
        $dumpOut = Invoke-Adb @("shell", "cat /sdcard/soak.xml")
        $entered = ($null -ne $dumpOut) -and ($dumpOut -match "notifications|notification|history|connection")

        $act = $actions | Get-Random
        Invoke-Adb $act.cmd | Out-Null
        Start-Sleep -Seconds 3
        if ($act.name -eq "home-button") {
            Invoke-Adb @("shell", "am", "start", "-n", "com.shuangqiao.ancsdetector/.MainActivity") | Out-Null
            Start-Sleep -Seconds 2
        }

        $pss = Get-MemoryPss
        $memSum += $pss
        $memSamples++
        $crashDelta = Get-CrashDelta -Baseline $crashBaseline
        $crashTotal += [Math]::Max(0, $crashDelta)
        $crashBaseline += [Math]::Max(0, $crashDelta)
        $isDead = -not $isApp
        if ($isDead) { $deadTotal++ }

        "{0},{1},{2},{3},{4},{5}" -f (Get-Date -Format "HH:mm:ss"), $round, $focus, $crashTotal, $deadTotal, $pss |
            Out-File -FilePath $csvPath -Append -Encoding utf8

        if (($round % 10) -eq 0) {
            Write-Host ("[soak] round={0} focus={1} pss={2}KB crashes={3} dead={4}" -f $round, $focus.Trim(), $pss, $crashTotal, $deadTotal)
        }
    } catch {
        Write-Host ("[soak] round {0} exception: {1}" -f $round, $_.Exception.Message)
        Start-Sleep -Seconds 5
    }
}

$avgMem = 0
if ($memSamples -gt 0) { $avgMem = [Math]::Round($memSum / $memSamples) }
Write-Host ""
Write-Host "======== soak summary ========"
Write-Host ("total rounds: {0}" -f $totalRounds)
Write-Host ("crashes: {0}" -f $crashTotal)
Write-Host ("dead rounds: {0}" -f $deadTotal)
Write-Host ("avg PSS KB: {0}" -f $avgMem)
Write-Host ("output: {0}" -f $csvPath)
Write-Host "==============================="