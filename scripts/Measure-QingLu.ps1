[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [ValidatePattern('^[A-Za-z0-9_-]{1,32}$')]
    [string]$Label,

    [ValidateRange(5, 180)]
    [int]$Seconds = 45,

    [ValidateRange(20, 240)]
    [int]$TargetFps = 120,

    [ValidatePattern('^[A-Za-z0-9_.]+$')]
    [string]$GamePackage = 'com.tencent.tmgp.pubgmhd',

    [ValidatePattern('^[^\x00-\x1f\x7f]{1,512}$')]
    [string]$Layer,

    [string]$Serial,
    [string]$AdbPath = 'adb',
    [string]$OutputDirectory = $PWD.Path
)

$ErrorActionPreference = 'Stop'
$adbExe = (Get-Command $AdbPath -CommandType Application -ErrorAction Stop).Source
$adbTarget = @()
if ($Serial) { $adbTarget = @('-s', $Serial) }
$recordPackage = 'com.silkrec.app'
$dumpService = "$recordPackage/com.literec.RecorderService"
$invariant = [Globalization.CultureInfo]::InvariantCulture

function Invoke-Adb {
    param([string[]]$Arguments, [switch]$Optional)
    $lines = @(& $adbExe @adbTarget @Arguments 2>$null)
    if ($LASTEXITCODE -ne 0) {
        if ($Optional) { return }
        throw "ADB failed for '$($Arguments[0])'. Verify the USB connection and debugging authorization."
    }
    return $lines
}

function Read-RecorderPid {
    $lines = @(Invoke-Adb -Arguments @('shell', "pidof $recordPackage") -Optional)
    $pids = @(($lines -join ' ') -split '\s+' | Where-Object { $_ -match '^\d+$' })
    if ($pids.Count -eq 1) { return [int]$pids[0] }

    # Legacy Android may only provide the default ps output.
    $pattern = '^\S+\s+(\d+)\s+.*\s' + [regex]::Escape($recordPackage) + '$'
    $processList = @(Invoke-Adb -Arguments @('shell', 'ps') -Optional)
    $pids = @($processList | ForEach-Object {
        if ($_.TrimEnd() -match $pattern) { [int]$Matches[1] }
    })
    if ($pids.Count -ne 1) { throw 'Start recording in QingLu, return to the game, then rerun this command.' }
    return $pids[0]
}

function Read-Probe {
    param([int]$ProcessId)
    $probe = "printf 'cpu_before '; cat /proc/uptime; printf 'proc_data '; cat /proc/$ProcessId/stat; printf 'cpu_after '; cat /proc/uptime; dumpsys activity service $dumpService --qinglu-perf; printf 'art_after '; cat /proc/uptime"
    $lines = @(Invoke-Adb -Arguments @('shell', $probe)) -join [char]10
    $cpuStart = [regex]::Match($lines, '(?m)^cpu_before (\d+(?:\.\d+)?) ')
    $cpuEnd = [regex]::Match($lines, '(?m)^cpu_after (\d+(?:\.\d+)?) ')
    $artEnd = [regex]::Match($lines, '(?m)^art_after (\d+(?:\.\d+)?) ')
    if (-not ($cpuStart.Success -and $cpuEnd.Success -and $artEnd.Success)) { throw 'Android did not return device uptime.' }
    $cpuStartSeconds = [double]::Parse($cpuStart.Groups[1].Value, $invariant)
    $cpuEndSeconds = [double]::Parse($cpuEnd.Groups[1].Value, $invariant)
    $artEndSeconds = [double]::Parse($artEnd.Groups[1].Value, $invariant)

    # /proc/<pid>/stat can include spaces and parentheses in (comm).
    $stat = [regex]::Match($lines, "(?m)^proc_data $ProcessId \([^\r\n]*\) ([A-Za-z] [^\r\n]+)$")
    $ticks = $null
    $startTicks = $null
    if ($stat.Success) {
        $fields = $stat.Groups[1].Value -split '\s+'
        if ($fields.Length -gt 19) {
            $ticks = [long]$fields[11] + [long]$fields[12]
            $startTicks = [long]$fields[19]
        }
    }
    $allocated = [regex]::Match($lines, '(?m)^\s*qinglu_art_bytes_allocated=(\d+)\s*$')
    $processCpu = [regex]::Match($lines, '(?m)^\s*qinglu_process_cpu_ms=(\d+)\s*$')
    $elapsed = [regex]::Match($lines, '(?m)^\s*qinglu_elapsed_ns=(\d+)\s*$')
    return [pscustomobject]@{
        CpuSeconds = ($cpuStartSeconds + $cpuEndSeconds) / 2
        ArtSeconds = ($cpuEndSeconds + $artEndSeconds) / 2
        Ticks = $ticks
        ProcessStartTicks = $startTicks
        ArtBytes = if ($allocated.Success) { [long]$allocated.Groups[1].Value } else { $null }
        ProcessCpuMillis = if ($processCpu.Success) { [long]$processCpu.Groups[1].Value } else { $null }
        ElapsedNs = if ($elapsed.Success) { [long]$elapsed.Groups[1].Value } else { $null }
    }
}

function Read-Memory {
    param([int]$ProcessId)
    $lines = @(Invoke-Adb -Arguments @('shell', "dumpsys meminfo $ProcessId") -Optional)
    $snapshot = [ordered]@{ PssKiB = $null; JavaHeapAllocKiB = $null; NativeHeapAllocKiB = $null }
    foreach ($line in $lines) {
        if ($line -match '^\s*TOTAL PSS:\s+(\d+)' -or $line -match '^\s*TOTAL\s+(\d+)\s+\d+') {
            $snapshot.PssKiB = [long]$Matches[1]
        }
        if ($line -match '^\s*(Native|Dalvik|Java) Heap\s+((?:\d+\s+){6,}\d+)\s*$') {
            $heap = $Matches[1]
            $columns = $Matches[2] -split '\s+'
            $metric = if ($heap -eq 'Native') { 'NativeHeapAllocKiB' } else { 'JavaHeapAllocKiB' }
            $snapshot[$metric] = [long]$columns[-2]
        }
    }
    return [pscustomobject]$snapshot
}

function Read-PresentTimes {
    param([string]$Name)
    # adb shell parses its argument in an Android POSIX shell. Quote layer names literally.
    $quotedName = "'" + $Name.Replace("'", "'\''") + "'"
    $rows = @(Invoke-Adb -Arguments @('shell', "dumpsys SurfaceFlinger --latency $quotedName") -Optional)
    $timestamps = foreach ($row in $rows) {
        if ($row -match '^\s*\d+\s+(\d+)\s+\d+\s*$') {
            $present = [long]$Matches[1]
            if ($present -gt 0 -and $present -lt [long]::MaxValue) { $present }
        }
    }
    return @($timestamps | Sort-Object -Unique)
}

function Find-GameLayer {
    $layers = @(Invoke-Adb -Arguments @('shell', 'dumpsys SurfaceFlinger --list') -Optional)
    $matching = @($layers | Where-Object {
        $_ -match '^\s*SurfaceView' -and $_.IndexOf($GamePackage, [StringComparison]::Ordinal) -ge 0
    })
    $activeLayers = @(foreach ($name in $matching) {
        $initial = @(Read-PresentTimes -Name $name)
        Start-Sleep -Milliseconds 200
        $current = @(Read-PresentTimes -Name $name)
        if ($initial.Count -gt 0 -and $current.Count -gt 0 -and $current[-1] -gt $initial[-1]) { $name }
    })
    if ($activeLayers.Count -eq 1) { return $activeLayers[0] }
    if ($activeLayers.Count -gt 1) {
        Write-Warning 'Multiple active game SurfaceViews. Pick the gameplay layer with -Layer. Candidates:'
        foreach ($name in $activeLayers) { Write-Host "  $name" }
    }
    return $null
}

function Find-Percentile {
    param([double[]]$Sorted, [double]$Percentile)
    return $Sorted[[int][Math]::Ceiling($Sorted.Count * $Percentile) - 1]
}

if ((Invoke-Adb -Arguments @('get-state')) -ne 'device') { throw 'ADB device is not ready.' }
$recordingPid = Read-RecorderPid
$clockOutput = @(Invoke-Adb -Arguments @('shell', 'getconf CLK_TCK') -Optional) -join ''
$clockTicks = if ($clockOutput.Trim() -match '^[1-9]\d*$') { [int]$clockOutput.Trim() } else { $null }

$destination = (Resolve-Path -LiteralPath $OutputDirectory).ProviderPath
$reportPath = Join-Path $destination "$Label.json"
$framePath = Join-Path $destination "$Label.frames.csv"
if ((Test-Path -LiteralPath $reportPath) -or (Test-Path -LiteralPath $framePath)) {
    throw "Report '$Label' already exists. Supply a new -Label."
}

$gameLayer = if ($Layer) { $Layer } else { Find-GameLayer }
$memoryBefore = Read-Memory -ProcessId $recordingPid
$firstProbe = Read-Probe -ProcessId $recordingPid
$presentTimes = [Collections.Generic.List[long]]::new()
$ringGaps = 0
$lastPresent = 0L
if ($gameLayer) {
    $ring = @(Read-PresentTimes -Name $gameLayer)
    if ($ring.Count -gt 0) {
        $lastPresent = $ring[-1]
        $presentTimes.Add($lastPresent)
    }
}
Write-Host "Sampling $Label for $Seconds seconds. Keep QingLu recording and stay in the same gameplay scene."
$watch = [Diagnostics.Stopwatch]::StartNew()
do {
    $remainingMs = [int][Math]::Max(0, ($Seconds * 1000) - $watch.ElapsedMilliseconds)
    if ($remainingMs -gt 0) { Start-Sleep -Milliseconds ([Math]::Min(250, $remainingMs)) }
    if ($gameLayer) {
        $ring = @(Read-PresentTimes -Name $gameLayer)
        if ($ring.Count -eq 0 -or $ring[-1] -lt $lastPresent) {
            $ringGaps++
        } else {
            if ($lastPresent -gt 0 -and $ring[-1] -gt $lastPresent -and $ring -notcontains $lastPresent) { $ringGaps++ }
            foreach ($present in $ring) {
                if ($present -gt $lastPresent) { $presentTimes.Add($present) }
            }
            $lastPresent = $ring[-1]
        }
    }
} while ($watch.Elapsed.TotalSeconds -lt $Seconds)

$lastProbe = Read-Probe -ProcessId $recordingPid
$memoryAfter = Read-Memory -ProcessId $recordingPid
if ((Read-RecorderPid) -ne $recordingPid -or
    ($null -ne $firstProbe.ProcessStartTicks -and $firstProbe.ProcessStartTicks -ne $lastProbe.ProcessStartTicks)) {
    throw 'QingLu restarted during the measurement. Restart recording and run a fresh sample.'
}

$cpuWindow = $lastProbe.CpuSeconds - $firstProbe.CpuSeconds
$artWindow = $lastProbe.ArtSeconds - $firstProbe.ArtSeconds
$cpuSource = $null
$cpuTime = $null
$cpuPercent = $null
$appClock = $null -ne $firstProbe.ElapsedNs -and $null -ne $lastProbe.ElapsedNs -and
    $lastProbe.ElapsedNs -gt $firstProbe.ElapsedNs
if ($appClock) { $artWindow = ($lastProbe.ElapsedNs - $firstProbe.ElapsedNs) / 1e9 }
if ($appClock -and $null -ne $firstProbe.ProcessCpuMillis -and
    $null -ne $lastProbe.ProcessCpuMillis -and $lastProbe.ProcessCpuMillis -ge $firstProbe.ProcessCpuMillis) {
    $cpuWindow = $artWindow
    $cpuTime = ($lastProbe.ProcessCpuMillis - $firstProbe.ProcessCpuMillis) / 1000.0
    $cpuSource = 'Android Process.getElapsedCpuTime()'
} elseif ($clockTicks -and $null -ne $firstProbe.Ticks -and $null -ne $lastProbe.Ticks -and
    $lastProbe.Ticks -ge $firstProbe.Ticks -and $cpuWindow -gt 0) {
    $cpuTime = ($lastProbe.Ticks - $firstProbe.Ticks) / $clockTicks
    $cpuSource = 'Android /proc/PID/stat (utime + stime)'
}
if ($null -ne $cpuTime) {
    $cpuPercent = [Math]::Round(100 * $cpuTime / $cpuWindow, 3)
} else {
    Write-Warning 'CPU unavailable. Use the instrumented APK and leave RecorderService running.'
}

$artBytes = $null
$artRate = $null
if ($null -ne $firstProbe.ArtBytes -and $null -ne $lastProbe.ArtBytes -and $lastProbe.ArtBytes -ge $firstProbe.ArtBytes -and $artWindow -gt 0) {
    $artBytes = $lastProbe.ArtBytes - $firstProbe.ArtBytes
    $artRate = [Math]::Round($artBytes / $artWindow, 1)
} else {
    Write-Warning 'Managed allocation rate unavailable. Use the instrumented APK and leave RecorderService running.'
}

$frameStats = $null
if ($ringGaps -eq 0 -and $presentTimes.Count -gt 2) {
    $intervals = [double[]]::new($presentTimes.Count - 1)
    $overBudget = 0
    $thresholdMs = 1.5 * 1000.0 / $TargetFps
    $csv = [Collections.Generic.List[string]]::new()
    $csv.Add('ActualPresentNs,IntervalMs')
    for ($index = 1; $index -lt $presentTimes.Count; $index++) {
        $intervalMs = ($presentTimes[$index] - $presentTimes[$index - 1]) / 1e6
        $intervals[$index - 1] = $intervalMs
        $csv.Add(('{0},{1}' -f $presentTimes[$index], $intervalMs.ToString('F6', $invariant)))
        if ($intervalMs -gt $thresholdMs) { $overBudget++ }
    }
    $frameSpan = ($presentTimes[$presentTimes.Count - 1] - $presentTimes[0]) / 1e9
    [Array]::Sort($intervals)
    $frameStats = [ordered]@{
        PresentationSpanSeconds = [Math]::Round($frameSpan, 3)
        Intervals = $intervals.Count
        AveragePresentedFps = [Math]::Round($intervals.Count / $frameSpan, 2)
        P50FrameTimeMs = [Math]::Round((Find-Percentile $intervals 0.50), 3)
        P95FrameTimeMs = [Math]::Round((Find-Percentile $intervals 0.95), 3)
        P99FrameTimeMs = [Math]::Round((Find-Percentile $intervals 0.99), 3)
        MaxFrameTimeMs = [Math]::Round($intervals[-1], 3)
        LongFrameThresholdMs = [Math]::Round($thresholdMs, 3)
        LongFramePercent = [Math]::Round(100 * $overBudget / $intervals.Count, 3)
    }
    [IO.File]::WriteAllLines($framePath, $csv, [Text.UTF8Encoding]::new($false))
} else {
    Write-Warning "Game frame jitter unavailable. Missing or discontinuous SurfaceFlinger presents ($ringGaps gaps)."
    Write-Host 'Run adb shell dumpsys SurfaceFlinger --list during gameplay, then pass the exact game layer with -Layer.'
}

$report = [pscustomobject][ordered]@{
    Label = $Label
    RecorderPid = $recordingPid
    CpuWindowSeconds = [Math]::Round($cpuWindow, 3)
    CpuCounterSource = $cpuSource
    CpuClockTicksPerSecond = $clockTicks
    CpuUserAndKernelSeconds = $cpuTime
    CpuPercentOfOneLogicalCore = $cpuPercent
    ArtWindowSeconds = [Math]::Round($artWindow, 3)
    ArtApproxAllocatedBytes = $artBytes
    ArtApproxAllocatedBytesPerSecond = $artRate
    MemoryBefore = $memoryBefore
    MemoryAfter = $memoryAfter
    GamePackage = $GamePackage
    GameLayer = $gameLayer
    GameTargetFps = $TargetFps
    SurfaceFlingerRingGaps = $ringGaps
    GamePresentation = $frameStats
}
$json = $report | ConvertTo-Json -Depth 6
[IO.File]::WriteAllText($reportPath, $json + [Environment]::NewLine, [Text.UTF8Encoding]::new($false))
$json
Write-Host "Saved $reportPath"
if ($frameStats) { Write-Host "Saved $framePath" }
