param(
    [ValidateSet('app','ai')][string[]]$Services = @('app','ai'),
    [string]$InvocationId
)
$ErrorActionPreference='Stop'
$runtimeDir=Join-Path $PSScriptRoot '.runtime'

function Test-Marker([string]$Command,[string]$Marker) {
    return $Command -and $Command.Replace('/','\').IndexOf($Marker.Replace('/','\'),[StringComparison]::OrdinalIgnoreCase) -ge 0
}
function Get-VerifiedProcess($Entry,[string]$Name,[string]$Marker) {
    if ($null -eq $Entry -or [int]$Entry.pid -le 0 -or $Entry.commandMarker -ne $Marker) { return $null }
    try {
        $candidate=Get-Process -Id ([int]$Entry.pid) -ErrorAction Stop
        $null=$candidate.Handle
        if ($candidate.StartTime.ToUniversalTime() -ne [DateTimeOffset]::Parse([string]$Entry.startedUtc).UtcDateTime) { return $null }
        $info=Get-CimInstance Win32_Process -Filter ('ProcessId='+$Entry.pid)
        $expectedName=if ($Name -eq 'ai') { '^python(w)?\.exe$' } else { '^java(w)?\.exe$' }
        if ($info.Name -notmatch $expectedName -or !(Test-Marker $info.CommandLine $Marker)) { return $null }
        return $candidate
    } catch { return $null }
}
function Process-Entry($Process,[string]$Marker) {
    return [pscustomobject]@{pid=$Process.Id;startedUtc=$Process.StartTime.ToUniversalTime().ToString('o');commandMarker=$Marker}
}
function Save-Record([string]$Path,$Record) {
    $temporary=$Path+'.tmp'
    $Record | ConvertTo-Json -Depth 8 | Set-Content -Encoding UTF8 -LiteralPath $temporary
    Move-Item -LiteralPath $temporary -Destination $Path -Force
}
function Matching-Children($Parent,[string]$Marker,$ExitUtc) {
    # Discover only server.py Python children during the proven parent lifetime.
    # ExitTime rejects children of a later process that reuses the parent's PID.
    foreach ($child in @(Get-CimInstance Win32_Process -Filter ('ParentProcessId='+$Parent.pid))) {
        if ($child.Name -notmatch '^python(w)?\.exe$' -or !(Test-Marker $child.CommandLine $Marker)) { continue }
        $process=Get-Process -Id $child.ProcessId -ErrorAction SilentlyContinue
        if ($null -eq $process) { continue }
        $entry=Process-Entry $process $Marker
        $started=[DateTimeOffset]::Parse($entry.startedUtc).UtcDateTime
        if ($started -lt [DateTimeOffset]::Parse($Parent.startedUtc).UtcDateTime) { continue }
        if ($null -ne $ExitUtc -and $started -gt $ExitUtc) { continue }
        if ($null -ne (Get-VerifiedProcess $entry 'ai' $Marker)) { $entry }
    }
}

$failed=@()
foreach ($name in $Services) {
    $recordPath=Join-Path $runtimeDir ($name+'.json')
    if (!(Test-Path -LiteralPath $recordPath)) { continue }
    try {
        $record=Get-Content -LiteralPath $recordPath -Raw -Encoding UTF8 | ConvertFrom-Json
        if ($InvocationId -and $record.invocationId -ne $InvocationId) { continue }
        $relativeMarker=if ($name -eq 'ai') { 'ai-service/server.py' } else { 'docversion-app/target/docversion-app-0.1.0-alpha.jar' }
        $marker=[IO.Path]::GetFullPath((Join-Path $PSScriptRoot $relativeMarker))
        if ($name -eq 'app' -and $record.commandMarker -ne $marker) {
            $evalJarDir=[IO.Path]::GetFullPath((Join-Path (Split-Path -Parent $PSScriptRoot) 'tmp')) + [IO.Path]::DirectorySeparatorChar
            $recordedMarker=[IO.Path]::GetFullPath([string]$record.commandMarker)
            if (!$recordedMarker.StartsWith($evalJarDir,[StringComparison]::OrdinalIgnoreCase) -or
                    [IO.Path]::GetFileName($recordedMarker) -notmatch '^v(?:15|16)-app-c[1-9][0-9]*\.jar$') {
                throw '소유 기록의 명령 표식이 예상 서비스와 다릅니다. 아무 프로세스도 종료하지 않았습니다.'
            }
            $marker=$recordedMarker
        }
        if ($record.commandMarker -ne $marker) { throw '소유 기록의 명령 표식이 예상 서비스와 다릅니다. 아무 프로세스도 종료하지 않았습니다.' }
        if ($null -eq $record.PSObject.Properties['descendants']) { $record | Add-Member NoteProperty descendants @() }
        $entries=New-Object System.Collections.Generic.List[object]
        $known=@{}
        foreach ($entry in @($record)+@($record.descendants)) {
            $key=[string]$entry.pid+'|'+$entry.startedUtc
            if (!$known.ContainsKey($key)) { $known[$key]=$true; $entries.Add($entry) }
        }
        for ($index=0;$index -lt $entries.Count;$index++) {
            if ($entries.Count -gt 64) { throw '소유 자식 프로세스 수가 예상 상한을 초과했습니다.' }
            $entry=$entries[$index]
            $process=Get-VerifiedProcess $entry $name $marker
            if ($null -eq $process) {
                if (Get-Process -Id ([int]$entry.pid) -ErrorAction SilentlyContinue) {
                    Write-Warning "$name PID $($entry.pid)는 시작 시각 또는 명령 표식이 달라 종료하지 않았습니다."
                }
                continue
            }
            $children=@()
            if ($name -eq 'ai') { $children=@(Matching-Children $entry $marker $null) }
            foreach ($child in $children) {
                $key=[string]$child.pid+'|'+$child.startedUtc
                if (!$known.ContainsKey($key)) { $known[$key]=$true; $entries.Add($child) }
            }
            $record.descendants=@($entries | Where-Object { $_.pid -ne $record.pid })
            Save-Record $recordPath $record
            # Recheck immediately before termination; never taskkill /T or stop by port.
            $process=Get-VerifiedProcess $entry $name $marker
            if ($null -eq $process) { continue }
            try { Stop-Process -InputObject $process -ErrorAction Stop }
            catch { if (!$process.HasExited) { throw } }
            if (!$process.WaitForExit(5000)) { throw "$name PID $($entry.pid)의 종료를 확인하지 못했습니다." }
            $exitUtc=$process.ExitTime.ToUniversalTime()
            if ($name -eq 'ai') {
                foreach ($child in @(Matching-Children $entry $marker $exitUtc)) {
                    $key=[string]$child.pid+'|'+$child.startedUtc
                    if (!$known.ContainsKey($key)) { $known[$key]=$true; $entries.Add($child) }
                }
                $record.descendants=@($entries | Where-Object { $_.pid -ne $record.pid })
                Save-Record $recordPath $record
            }
            Write-Output "$name 소유 프로세스 $($entry.pid) 종료 확인"
        }
        $remaining=@($entries | Where-Object { $null -ne (Get-VerifiedProcess $_ $name $marker) })
        if ($remaining.Count -gt 0) { throw "$name 소유 프로세스가 남아 있습니다. 소유 기록을 보존합니다." }
        Remove-Item -LiteralPath $recordPath
        Write-Output "$name 소유 launcher/기록된 자식 종료 확인 완료"
    } catch {
        $failed += $name
        Write-Warning "$name 종료 확인 실패: $($_.Exception.Message)"
    }
}
if ($failed.Count -gt 0) { throw ('소유 프로세스 종료를 확인하지 못했습니다: '+($failed -join ', ')) }
# Shared Docker containers, networks, and all volumes are deliberately left alone.
