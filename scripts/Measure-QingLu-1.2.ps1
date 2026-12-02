#requires -Version 5.1
<#
.SYNOPSIS
Collect QingLu A/B frame times, SurfaceFlinger composition snapshots, and memory.
.EXAMPLE
.\Measure-QingLu-1.2.ps1 -Label baseline11_A -TargetFps 120
.EXAMPLE
.\Measure-QingLu-1.2.ps1 -Label candidate12_memory -Cycles 5 -MediaWalk
.EXAMPLE
.\Measure-QingLu-1.2.ps1 -Mode Snapshot -Label idle
#>
[CmdletBinding()]
param(
    [ValidatePattern('^[A-Za-z0-9_-]{1,32}$')]
    [string]$Label = ('qinglu-{0}' -f (Get-Date -Format 'yyyyMMdd-HHmmss')),
    [ValidateSet('Session', 'Snapshot')]
    [string]$Mode = 'Session',
    [ValidateRange(1, 10)]
    [int]$Cycles = 1,
    [ValidateRange(5, 180)]
    [int]$Seconds = 45,
    [ValidateRange(20, 240)]
    [int]$TargetFps = 120,
    [ValidateRange(1, 12)]
    [int]$MemorySamples = 3,
    [switch]$MediaWalk,
    [ValidatePattern('^[A-Za-z0-9_.]+$')]
    [string]$GamePackage = 'com.tencent.tmgp.pubgmhd',
    [ValidatePattern('^[^\x00-\x1f\x7f]{1,512}$')]
    [string]$Layer,
    [ValidatePattern('^[^\x00-\x1f\x7f]{1,512}$')]
    [string]$OverlayLayer,
    [ValidatePattern('^[A-Za-z0-9.:\[\]_-]{1,128}$')]
    [string]$Serial,
    [string]$AdbPath = 'adb',
    [string]$OutputDirectory = (Join-Path $PSScriptRoot 'QingLu-Measurements')
)

$ErrorActionPreference = 'Stop'
$package = 'com.silkrec.app'
$component = "$package/com.literec.RecorderService"
$adbExe = (Get-Command $AdbPath -CommandType Application).Source
$sampler = Join-Path $PSScriptRoot 'Measure-QingLu.ps1'
$utf8 = [Text.UTF8Encoding]::new($false)

function Get-ReadyDevice {
    $rows = @(& $adbExe devices -l)
    if ($LASTEXITCODE -ne 0) { throw 'ADB could not list devices.' }
    $ready = @(foreach ($row in $rows) {
        if ($row -match '^(\S+)\s+device(?:\s|$)') { $Matches[1] }
    })
    if ($Serial) {
        if ($ready -notcontains $Serial) { throw "ADB device '$Serial' is not authorized or connected." }
        return $Serial
    }
    $physical = @($ready | Where-Object { $_ -notmatch '^emulator-' })
    if ($physical.Count -ne 1) {
        throw 'Connect one authorized tablet with USB debugging or select its serial with -Serial.'
    }
    return $physical[0]
}

function Invoke-Device {
    param([string[]]$Arguments, [switch]$Optional)
    $lines = @(& $adbExe -s $device @Arguments 2>$null)
    if ($LASTEXITCODE -ne 0) {
        if ($Optional) { return }
        throw "ADB command failed on '$device'. Check the device connection."
    }
    $lines
}

function Save-Raw {
    param([string]$Name, [AllowEmptyCollection()][string[]]$Lines)
    [IO.File]::WriteAllLines((Join-Path $folder $Name), $Lines, $utf8)
}

function Parse-MemorySummary {
    param([string[]]$Lines)
    $summary = [ordered]@{
        JavaHeapPssKiB = $null
        NativeHeapPssKiB = $null
        GraphicsPssKiB = $null
        TotalPssKiB = $null
        TotalSwapPssKiB = $null
    }
    $labels = @{
        'Java Heap' = 'JavaHeapPssKiB'
        'Native Heap' = 'NativeHeapPssKiB'
        'Graphics' = 'GraphicsPssKiB'
    }
    foreach ($line in $Lines) {
        if ($line -match '^\s*(Java Heap|Native Heap|Graphics):\s+([\d,]+)(?:\s|$)') {
            $summary[$labels[$Matches[1]]] = [long]($Matches[2] -replace ',', '')
        }
        if ($line -match '\bTOTAL PSS:\s+([\d,]+)' -or $line -match '^\s*TOTAL:\s+([\d,]+)') {
            $summary.TotalPssKiB = [long]($Matches[1] -replace ',', '')
        }
        if ($line -match '\bTOTAL SWAP(?: PSS)?:\s+([\d,]+)') {
            $summary.TotalSwapPssKiB = [long]($Matches[1] -replace ',', '')
        }
    }
    [pscustomobject]$summary
}

function Save-MemorySnapshot {
    param([string]$Name, [double]$AfterSaveSeconds = -1)
    $lines = @(Invoke-Device @('shell', 'dumpsys', 'meminfo', '-a', $package))
    Save-Raw "$Name.meminfo.txt" $lines
    [pscustomobject]@{
        Phase = $Name
        Utc = [DateTimeOffset]::UtcNow.ToString('o')
        SecondsAfterSavePrompt = if ($AfterSaveSeconds -ge 0) { [Math]::Round($AfterSaveSeconds, 2) } else { $null }
        Raw = "$Name.meminfo.txt"
        Pss = Parse-MemorySummary $lines
    }
}

function Parse-CompositionRows {
    param([string[]]$Lines, [string[]]$Names)
    $display = $null
    $pending = $null
    foreach ($line in $Lines) {
        $value = $line.Trim()
        if ($value -match '^Display\s+.+') {
            $display = $value
            $pending = $null
            continue
        }
        if ($Names -ccontains $value) {
            $pending = $value
            continue
        }
        if ($value -notmatch '\|') { continue }
        $fields = @($value.Split('|') | ForEach-Object { $_.Trim() })
        if ($pending -and $fields.Count -ge 4 -and $fields[0] -match '^-?\d+$') {
            $name = $pending
            $nativeMode = $fields[2]
            $windowType = $fields[1]
            $pending = $null
        } else {
            $name = $fields | Where-Object { $Names -ccontains $_ } | Select-Object -First 1
            $nativeMode = $fields | Where-Object { $_ -match '^(DEVICE|CLIENT|HWC|GLES|CURSOR|SOLID_COLOR|SIDEBAND)$' } | Select-Object -First 1
            $windowType = $null
        }
        if (!$name -or $nativeMode -notmatch '^(DEVICE|CLIENT|HWC|GLES|CURSOR|SOLID_COLOR|SIDEBAND)$') { continue }
        [pscustomobject]@{
            Display = $display
            Layer = $name
            WindowType = $windowType
            Composition = $nativeMode
            Path = switch ($nativeMode) {
                { $_ -in 'DEVICE', 'HWC' } { 'HWC'; break }
                { $_ -in 'CLIENT', 'GLES' } { 'CLIENT/GLES'; break }
                default { $_ }
            }
        }
    }
}

function Save-CompositionSnapshot {
    param([string]$Name)
    $layers = @(Invoke-Device @('shell', 'dumpsys', 'SurfaceFlinger', '--list') -Optional)
    $hwc = @(Invoke-Device @('shell', 'dumpsys', 'SurfaceFlinger', '--hwclayers') -Optional)
    $full = @(Invoke-Device @('shell', 'dumpsys', 'SurfaceFlinger') -Optional)
    Save-Raw "$Name.layers.txt" $layers
    Save-Raw "$Name.hwclayers.txt" $hwc
    Save-Raw "$Name.surfaceflinger.txt" $full
    $matching = if ($OverlayLayer) { @($OverlayLayer) } else {
        @($layers | ForEach-Object { $_.Trim() } |
            Where-Object { $_ -match 'com\.silkrec\.app|com\.literec|QingLu|LiteRec|\u8F7B\u5F55|\u8F15\u9304' } |
            Select-Object -Unique -First 20)
    }
    $rows = @(Parse-CompositionRows $hwc $matching)
    if (!$rows.Count) { $rows = @(Parse-CompositionRows $full $matching) }
    $observations = @($rows | Where-Object { $OverlayLayer -or $_.WindowType -in '2002', '2003', '2006', '2038' })
    $index = 0
    $presents = @(foreach ($layerName in $observations.Layer | Select-Object -Unique) {
        if (!$layerName) { continue }
        $index++
        $escaped = "'" + $layerName.Replace("'", "'\''") + "'"
        $lines = @(Invoke-Device @('shell', "dumpsys SurfaceFlinger --latency $escaped") -Optional)
        Save-Raw "$Name.overlay-$index.latency.txt" $lines
        $timestamps = @($lines | ForEach-Object {
            if ($_ -match '^\s*\d+\s+(\d+)\s+\d+\s*$') {
                $ns = [long]$Matches[1]
                if ($ns -gt 0 -and $ns -lt [long]::MaxValue) { $ns }
            }
        } | Sort-Object -Unique)
        [pscustomobject]@{ Layer = $layerName; ActualPresentNs = $timestamps; Raw = "$Name.overlay-$index.latency.txt" }
    })
    [pscustomobject]@{
        Phase = $Name
        CandidateLayers = @($matching)
        LayerRows = $rows
        OverlayComposition = $observations
        OverlayPresentationHistory = $presents
        Raw = "$Name.surfaceflinger.txt"
    }
}

function Get-PerfFields {
    param([string]$Text)
    $fields = [ordered]@{}
    foreach ($match in [regex]::Matches($Text, '\b([a-z][a-z0-9_]*)=(-?\d+)(?:\s|$)')) {
        $fields[$match.Groups[1].Value] = [long]$match.Groups[2].Value
    }
    return ,$fields
}

function Get-ElapsedMs {
    param([Collections.IDictionary]$Values, [string]$From, [string]$To)
    if ($Values[$From] -gt 0 -and $Values[$To] -ge $Values[$From]) {
        [Math]::Round(($Values[$To] - $Values[$From]) / 1e6, 3)
    }
}

function Read-SessionPerf {
    param([string]$Prefix, [string[]]$Before)
    $lines = @(Invoke-Device @('logcat', '-d', '-v', 'brief', '-s', 'QingLuPerf:D', '*:S') -Optional)
    Save-Raw "$Prefix.perf-logcat.txt" $lines
    $active = $Before | Where-Object { $_ -match 'qinglu_session_perf=' } | Select-Object -Last 1
    if (!$active) { return }
    $session = (Get-PerfFields $active)['session_ns']
    if (!$session) { return }
    $matching = $lines | Where-Object { $_ -match "\bsession_ns=$session(?:\s|$)" } | Select-Object -Last 1
    if (!$matching) { return }
    $v = Get-PerfFields $matching
    [pscustomobject]@{
        Counters = $v
        StartToFirstWriteMs = Get-ElapsedMs $v 'start_requested_ns' 'first_sample_ns'
        FirstWriteToRedDotMs = Get-ElapsedMs $v 'first_sample_ns' 'recording_ns'
        StopToSavingMs = Get-ElapsedMs $v 'stop_requested_ns' 'saving_ns'
        StopToProducersClosedMs = Get-ElapsedMs $v 'stop_requested_ns' 'producers_closed_ns'
        MuxerCloseMs = Get-ElapsedMs $v 'muxer_close_start_ns' 'muxer_release_ns'
        StopToVerifiedMs = Get-ElapsedMs $v 'stop_requested_ns' 'verified_ns'
        StopToPublishedMs = Get-ElapsedMs $v 'stop_requested_ns' 'published_ns'
        StopToCompleteMs = Get-ElapsedMs $v 'stop_requested_ns' 'completed_ns'
    }
}

$device = Get-ReadyDevice
if ($Mode -eq 'Session' -and !(Test-Path -LiteralPath $sampler -PathType Leaf)) {
    throw "Place Measure-QingLu.ps1 next to this script. It provides the game frame sampler."
}
$folder = Join-Path ([IO.Path]::GetFullPath($OutputDirectory)) $Label
if (Test-Path -LiteralPath $folder) { throw "Report '$Label' already exists. Choose a different -Label." }
[void][IO.Directory]::CreateDirectory($folder)
$model = (Invoke-Device @('shell', 'getprop', 'ro.product.model')) -join ' '
$api = (Invoke-Device @('shell', 'getprop', 'ro.build.version.sdk')) -join ' '
$build = (Invoke-Device @('shell', 'getprop', 'ro.build.fingerprint')) -join ' '
$mem = [Collections.Generic.List[object]]::new()
$surface = [Collections.Generic.List[object]]::new()
$runs = [Collections.Generic.List[object]]::new()
Save-Raw 'thermal-before.txt' @(Invoke-Device @('shell', 'dumpsys', 'thermalservice') -Optional)

if ($Mode -eq 'Snapshot') {
    $mem.Add((Save-MemorySnapshot 'snapshot'))
    $surface.Add((Save-CompositionSnapshot 'snapshot'))
} else {
    [void](Read-Host 'Keep QingLu idle with the floating capsule visible, then press Enter')
    $mem.Add((Save-MemorySnapshot 'idle'))
    if ($MediaWalk) {
        [void](Read-Host 'Scroll a large library, leave it open, then press Enter')
        $mem.Add((Save-MemorySnapshot 'library'))
        [void](Read-Host 'Open a long video in the editor, then press Enter')
        $mem.Add((Save-MemorySnapshot 'editor'))
        [void](Read-Host 'Return to the game, then press Enter')
        $mem.Add((Save-MemorySnapshot 'after-editor'))
    }
    for ($cycle = 1; $cycle -le $Cycles; $cycle++) {
        $prefix = 'cycle-{0:d2}' -f $cycle
        [void](Read-Host "Start recording in the same gameplay scene for $prefix, then press Enter")
        $service = @(Invoke-Device @('shell', 'dumpsys', 'activity', 'service', $component, '--qinglu-perf') -Optional)
        Save-Raw "$prefix.service.txt" $service
        $mem.Add((Save-MemorySnapshot "$prefix-recording-start"))
        $surface.Add((Save-CompositionSnapshot "$prefix-recording-before"))

        $runArgs = @{ Label = $prefix; Seconds = $Seconds; TargetFps = $TargetFps; GamePackage = $GamePackage
            Serial = $device; AdbPath = $adbExe; OutputDirectory = $folder }
        if ($Layer) { $runArgs.Layer = $Layer }
        & $sampler @runArgs | Out-Null
        $frameReport = Get-Content -LiteralPath (Join-Path $folder "$prefix.json") -Raw | ConvertFrom-Json

        # Keep heavy dumps outside the game frame measurement window.
        for ($sample = 1; $sample -le $MemorySamples; $sample++) {
            $mem.Add((Save-MemorySnapshot "$prefix-recording-$sample"))
            if ($sample -lt $MemorySamples) { Start-Sleep -Seconds 2 }
        }
        $surface.Add((Save-CompositionSnapshot "$prefix-recording-after"))
        [void](Read-Host "Stop the recording and wait for the save result for $prefix, then press Enter")
        $sinceSave = [Diagnostics.Stopwatch]::StartNew()
        foreach ($offset in @(0, 15, 60)) {
            $remaining = [int][Math]::Max(0, ($offset * 1000) - $sinceSave.ElapsedMilliseconds)
            if ($remaining -gt 0) { Start-Sleep -Milliseconds $remaining }
            $mem.Add((Save-MemorySnapshot "$prefix-stopped-$offset" $sinceSave.Elapsed.TotalSeconds))
        }
        $runs.Add([pscustomobject]@{
            Phase = $prefix
            GamePresentation = $frameReport.GamePresentation
            SurfaceFlingerRingGaps = $frameReport.SurfaceFlingerRingGaps
            CpuPercentOfOneLogicalCore = $frameReport.CpuPercentOfOneLogicalCore
            ArtApproxAllocatedBytesPerSecond = $frameReport.ArtApproxAllocatedBytesPerSecond
            DebugSession = Read-SessionPerf $prefix $service
        })
    }
}

Save-Raw 'thermal-after.txt' @(Invoke-Device @('shell', 'dumpsys', 'thermalservice') -Optional)
$report = [pscustomobject][ordered]@{
    Label = $Label
    Device = $device
    Model = $model
    Api = $api
    AndroidBuild = $build
    Mode = $Mode
    TargetFps = $TargetFps
    Memory = $mem.ToArray()
    HardwareCompositionSnapshots = $surface.ToArray()
    Runs = $runs.ToArray()
}
$reportPath = Join-Path $folder 'report.json'
[IO.File]::WriteAllText($reportPath, (($report | ConvertTo-Json -Depth 12) + [Environment]::NewLine), $utf8)
Write-Host "Saved $reportPath"
$report
