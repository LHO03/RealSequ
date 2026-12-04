param(
    [ValidateSet('5','6','9')][string[]]$Modules = @('5','6','9'),
    [ValidateRange(1,65535)][int]$Port = 8080,
    [ValidateRange(1,600)][int]$AiReadyTimeoutSeconds = 120,
    [ValidateRange(1,600)][int]$AppReadyTimeoutSeconds = 180,
    [switch]$SkipBuild,
    [string]$JarPath,
    [string]$ContextModelDir,
    [string]$ContextModelSha256,
    [string]$AiPythonPath,
    [ValidateSet('auto','cpu','cuda')][string]$AiDevice = 'cpu'
)
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$runtimeDir = Join-Path $PSScriptRoot '.runtime'
[IO.Directory]::CreateDirectory($runtimeDir) | Out-Null
$pythonInput = if ($AiPythonPath) { $AiPythonPath } elseif ($env:DOCVERSION_AI_PYTHON) { $env:DOCVERSION_AI_PYTHON } else { '.venv-dlp/Scripts/python.exe' }
$modelInput = if ($ContextModelDir) { $ContextModelDir } elseif ($env:DOCVERSION_CONTEXT_MODEL_DIR) { $env:DOCVERSION_CONTEXT_MODEL_DIR }
    else { 'docversion/models/context_v2_hard_negative_fresh_v1/mbert/trial_000/seed_42/best' }
$pythonExe = if ([IO.Path]::IsPathRooted($pythonInput)) { [IO.Path]::GetFullPath($pythonInput) }
    else { [IO.Path]::GetFullPath((Join-Path $projectRoot $pythonInput)) }
$contextModel = if ([IO.Path]::IsPathRooted($modelInput)) { [IO.Path]::GetFullPath($modelInput) }
    else { [IO.Path]::GetFullPath((Join-Path $projectRoot $modelInput)) }
$defaultContextSha256 = '042d4e83def8a7ecfe871f7ddad1dc0b29aca4261de9a2bd0837462534e05f53'
$usingDefaultContextModel = !$ContextModelDir -and !$env:DOCVERSION_CONTEXT_MODEL_DIR
$shaInput = if ($ContextModelSha256) { $ContextModelSha256 } elseif ($env:DOCVERSION_CONTEXT_MODEL_SHA256) { $env:DOCVERSION_CONTEXT_MODEL_SHA256 }
    elseif ($usingDefaultContextModel) { $defaultContextSha256 } else { $null }
if ($JarPath -and !$SkipBuild) { throw '-JarPath 사용 시 -SkipBuild를 지정하세요.' }
if ($JarPath -and ![IO.Path]::IsPathRooted($JarPath)) { throw '-JarPath는 절대 경로여야 합니다.' }
$jarFile = if ($JarPath) { [IO.Path]::GetFullPath($JarPath) }
    else { [IO.Path]::GetFullPath((Join-Path $PSScriptRoot 'docversion-app/target/docversion-app-0.1.0-alpha.jar')) }
if ($JarPath) {
    $evalJarDir = [IO.Path]::GetFullPath((Join-Path $projectRoot 'tmp')) + [IO.Path]::DirectorySeparatorChar
    if (!$jarFile.StartsWith($evalJarDir, [StringComparison]::OrdinalIgnoreCase) -or
            [IO.Path]::GetFileName($jarFile) -notmatch '^v(?:15|16)-app-c[1-9][0-9]*\.jar$') {
        throw '-JarPath는 작업 공간 tmp/v15-app-cN.jar 또는 tmp/v16-app-cN.jar 경로만 허용합니다.'
    }
}
$aiScript = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot 'ai-service/server.py'))
$invocationId = [Guid]::NewGuid().ToString()

function Quoted([string]$Value) { return '"' + $Value + '"' }
function Test-Marker([string]$Command,[string]$Marker) {
    return $Command -and $Command.Replace('/','\').IndexOf($Marker.Replace('/','\'),[StringComparison]::OrdinalIgnoreCase) -ge 0
}
function Get-OwnedProcess($Entry) {
    try {
        $candidate = Get-Process -Id ([int]$Entry.pid) -ErrorAction Stop
        $null = $candidate.Handle
        $expected = [DateTimeOffset]::Parse([string]$Entry.startedUtc).UtcDateTime
        if ($candidate.StartTime.ToUniversalTime() -ne $expected) { return $null }
        $info = Get-CimInstance Win32_Process -Filter ('ProcessId='+$Entry.pid)
        if (!(Test-Marker $info.CommandLine $Entry.commandMarker)) { return $null }
        return $candidate
    } catch { return $null }
}
function Process-Entry($Process,[string]$Marker) {
    return [pscustomobject]@{pid=$Process.Id; startedUtc=$Process.StartTime.ToUniversalTime().ToString('o'); commandMarker=$Marker}
}
function Save-Record([string]$Name,$Record) {
    $path = Join-Path $runtimeDir ($Name+'.json')
    $temporary = $path+'.tmp'
    $Record | ConvertTo-Json -Depth 8 | Set-Content -Encoding UTF8 -LiteralPath $temporary
    Move-Item -LiteralPath $temporary -Destination $path -Force
}
function Refresh-Owned([string]$Name,$Record) {
    # Preserve a separate PID/start-time/marker receipt for venv's real Python.
    # Never discover ownership through an unverified or already dead parent PID.
    $entries = @($Record) + @($Record.descendants)
    $known = @{}
    foreach ($entry in $entries) { $known[([string]$entry.pid+'|'+$entry.startedUtc)]=$entry }
    if ($Name -eq 'ai') {
        $queue = New-Object System.Collections.Queue
        foreach ($entry in $entries) { $queue.Enqueue($entry) }
        while ($queue.Count -gt 0 -and $known.Count -lt 64) {
            $parent = $queue.Dequeue()
            if ($null -eq (Get-OwnedProcess $parent)) { continue }
            foreach ($child in @(Get-CimInstance Win32_Process -Filter ('ParentProcessId='+$parent.pid))) {
                if ($child.Name -notmatch '^python(w)?\.exe$' -or !(Test-Marker $child.CommandLine $Record.commandMarker)) { continue }
                $childProcess = Get-Process -Id $child.ProcessId -ErrorAction SilentlyContinue
                if ($null -eq $childProcess) { continue }
                $item = Process-Entry $childProcess $Record.commandMarker
                if ([DateTimeOffset]::Parse($item.startedUtc) -lt [DateTimeOffset]::Parse($parent.startedUtc)) { continue }
                $key = [string]$item.pid+'|'+$item.startedUtc
                if (!$known.ContainsKey($key)) { $known[$key]=$item; $queue.Enqueue($item) }
            }
        }
    }
    $Record.descendants = @($known.Values | Where-Object { $_.pid -ne $Record.pid })
    Save-Record $Name $Record
}
function Save-Owned([string]$Name,$Process,[string]$Marker) {
    $entry = Process-Entry $Process $Marker
    $record = [pscustomobject]@{schemaVersion=2; service=$Name; invocationId=$invocationId;
        pid=$entry.pid; startedUtc=$entry.startedUtc; commandMarker=$entry.commandMarker; descendants=@()}
    if ($null -eq (Get-OwnedProcess $record)) { throw "$Name 프로세스가 시작 직후 종료되었거나 소유 정보를 확인하지 못했습니다." }
    Refresh-Owned $Name $record
    return $record
}
function Assert-AppNotRunning {
    if (Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue) {
        throw "$Port 앱 포트가 이미 사용 중입니다. 소유 앱은 stop-triple.ps1로 종료하세요. 다른 프로세스는 자동 종료하지 않습니다."
    }
    $path = Join-Path $runtimeDir 'app.json'
    if (Test-Path -LiteralPath $path) {
        $record = Get-Content -LiteralPath $path -Raw -Encoding UTF8 | ConvertFrom-Json
        if ($null -ne (Get-OwnedProcess $record)) { throw '기존 소유 앱이 실행 중입니다. 준비 중이거나 다른 포트일 수 있으므로 stop-triple.ps1로 먼저 종료하세요.' }
    }
}
function Wait-Ready([string]$Name,[string]$Uri,[int]$TimeoutSeconds,$Record) {
    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
    while ([DateTime]::UtcNow -lt $deadline) {
        Refresh-Owned $Name $Record
        $alive = @((@($Record)+@($Record.descendants)) | Where-Object { $null -ne (Get-OwnedProcess $_) })
        if ($alive.Count -eq 0) { throw "$Name 프로세스가 준비 전에 종료되었습니다. .runtime/$Name.stderr.log 및 $Name.stdout.log를 확인하세요." }
        $remaining = [Math]::Max(1,[Math]::Min(2,[int][Math]::Ceiling(($deadline-[DateTime]::UtcNow).TotalSeconds)))
        $response = $null
        try { $response = Invoke-RestMethod -Uri $Uri -TimeoutSec $remaining } catch {
            # STARTING/DOWN are intentionally returned as HTTP 503 by Python.
            try {
                $remote = $_.Exception.Response
                if ($null -ne $remote.Content) {
                    $response = $remote.Content.ReadAsStringAsync().GetAwaiter().GetResult() | ConvertFrom-Json
                } else {
                    $reader = New-Object IO.StreamReader($remote.GetResponseStream())
                    try { $response = $reader.ReadToEnd() | ConvertFrom-Json } finally { $reader.Dispose() }
                }
            } catch {}
        }
        if ($null -ne $response) {
            if ($response.status -eq 'UP') { return }
            if ($response.status -eq 'DOWN' -or $response.status -eq 'OUT_OF_SERVICE') {
                throw "$Name 상태가 $($response.status)입니다. .runtime/$Name.stderr.log 및 $Name.stdout.log를 확인하세요."
            }
        }
        $pause = [Math]::Min(500,[Math]::Max(0,($deadline-[DateTime]::UtcNow).TotalMilliseconds))
        if ($pause -gt 0) { Start-Sleep -Milliseconds ([int]$pause) }
    }
    throw "$Name 준비 대기 $TimeoutSeconds 초를 초과했습니다. .runtime/$Name.stderr.log 및 $Name.stdout.log를 확인하세요."
}

# Fail before Docker/build/AI startup if the application's port is occupied.
Assert-AppNotRunning
if (($Modules -contains '6') -and $Port -eq 8060) { throw '앱 포트는 AI 서비스 포트 8060과 달라야 합니다.' }
if ($Modules -contains '6') {
    if (!$shaInput -or $shaInput -notmatch '^[0-9a-fA-F]{64}$') {
        throw '문맥 모델 SHA-256 64자리가 필요합니다: -ContextModelSha256 또는 DOCVERSION_CONTEXT_MODEL_SHA256.'
    }
    $expectedContextSha256 = $shaInput.ToLowerInvariant()
    if (!(Test-Path -LiteralPath $pythonExe -PathType Leaf)) { throw "AI Python 실행 파일이 없습니다: $pythonExe (-AiPythonPath 또는 DOCVERSION_AI_PYTHON을 지정하세요.)" }
    foreach ($relative in @('config.json','model.safetensors','training_metadata.json','tokenizer/adapter.json','tokenizer/tokenizer_config.json')) {
        if (!(Test-Path -LiteralPath (Join-Path $contextModel $relative) -PathType Leaf)) {
            throw "문맥 모델 파일이 없습니다: $relative / $contextModel (-ContextModelDir 또는 DOCVERSION_CONTEXT_MODEL_DIR을 지정하세요.)"
        }
    }
    $contextModelSha256 = (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $contextModel 'model.safetensors')).Hash.ToLowerInvariant()
    if ($contextModelSha256 -ne $expectedContextSha256) {
        throw '문맥 모델 SHA-256이 요청한 값과 다릅니다.'
    }
}
Push-Location $PSScriptRoot
try {
    & docker compose up -d mariadb mailhog
    if ($LASTEXITCODE -ne 0) { throw 'Docker Desktop을 시작한 뒤 다시 실행하세요.' }
    if (!$SkipBuild) {
        $mavenRepo = Join-Path $env:USERPROFILE '.m2/repository'
        & mvn -q ("-Dmaven.repo.local=" + $mavenRepo) -DskipTests package
        if ($LASTEXITCODE -ne 0) { throw 'Java 빌드 실패' }
    }
    if (!(Test-Path -LiteralPath $jarFile)) { throw '앱 JAR이 없습니다. -SkipBuild 없이 실행하세요.' }
    if ($Modules -contains '6') {
        $health=$null
        try { $health=Invoke-RestMethod 'http://127.0.0.1:8060/health' -TimeoutSec 2 } catch {}
        if ($health -and $health.status -eq 'UP') {
            if ($health.model.checkpointSha256 -ne $contextModelSha256) {
                throw '8060 포트의 기존 AI 서비스가 선택한 문맥 모델과 다릅니다. 기존 서비스를 직접 확인하고 종료한 뒤 다시 실행하세요.'
            }
            Write-Output '이미 UP인 AI 서비스를 재사용합니다. 새 소유 PID를 등록하거나 비소유 서비스를 종료하지 않습니다.'
        } else {
            if (Get-NetTCPConnection -LocalPort 8060 -State Listen -ErrorAction SilentlyContinue) { throw '8060 포트가 이미 사용 중이지만 AI가 UP이 아닙니다. 기존 프로세스는 자동 종료하지 않습니다.' }
            $oldPath = Join-Path $runtimeDir 'ai.json'
            if (Test-Path -LiteralPath $oldPath) {
                $oldRecord=Get-Content -LiteralPath $oldPath -Raw -Encoding UTF8 | ConvertFrom-Json
                foreach ($oldEntry in @($oldRecord)+@($oldRecord.descendants)) {
                    if ($null -ne (Get-OwnedProcess $oldEntry)) { throw '기존 소유 AI 프로세스가 준비 중입니다. stop-triple.ps1로 먼저 정리하세요.' }
                }
            }
            $aiProcess=Start-Process -FilePath $pythonExe -ArgumentList @((Quoted $aiScript),'--context-model',(Quoted $contextModel),'--expected-checkpoint-sha256',$expectedContextSha256,'--device',$AiDevice,'--host','127.0.0.1','--port','8060') -WorkingDirectory $projectRoot -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $runtimeDir 'ai.stdout.log') -RedirectStandardError (Join-Path $runtimeDir 'ai.stderr.log')
            $aiRecord=Save-Owned 'ai' $aiProcess $aiScript
            Write-Output "AI 준비 대기 (최대 $AiReadyTimeoutSeconds 초, launcher PID $($aiProcess.Id))"
            Wait-Ready 'ai' 'http://127.0.0.1:8060/health' $AiReadyTimeoutSeconds $aiRecord
        }
    }
    Assert-AppNotRunning
    $javaArguments=@('-jar',(Quoted $jarFile),"--server.port=$Port",'--docversion.ai.base-url=http://127.0.0.1:8060',
        ('--docversion.modules.dlp='+($Modules -contains '5').ToString().ToLowerInvariant()),
        ('--docversion.modules.ai='+($Modules -contains '6').ToString().ToLowerInvariant()),
        ('--docversion.modules.versioning='+($Modules -contains '9').ToString().ToLowerInvariant()),
        '--spring.mail.properties.mail.smtp.localhost=localhost',
        '--spring.mail.properties.mail.smtp.connectiontimeout=3000',
        '--spring.mail.properties.mail.smtp.timeout=3000',
        '--spring.mail.properties.mail.smtp.writetimeout=3000',
        '--logging.level.com.docversion.mapper=INFO')
    $appProcess=Start-Process -FilePath 'java' -ArgumentList $javaArguments -WorkingDirectory $PSScriptRoot -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $runtimeDir 'app.stdout.log') -RedirectStandardError (Join-Path $runtimeDir 'app.stderr.log')
    $appRecord=Save-Owned 'app' $appProcess $jarFile
    Write-Output "앱 준비 대기 (최대 $AppReadyTimeoutSeconds 초, PID $($appProcess.Id))"
    Wait-Ready 'app' "http://127.0.0.1:$Port/actuator/health" $AppReadyTimeoutSeconds $appRecord
    Write-Output "준비 완료 / 선택 모듈: $($Modules -join ', ') / 앱 PID $($appProcess.Id)"
    Write-Output "GUI: http://localhost:$Port"
    if ($Modules -contains '6') { Write-Output 'AI 독립 GUI: http://127.0.0.1:8060' }
    Write-Output '설정 변경은 앱 재시작 후 적용됩니다. 종료: .\stop-triple.ps1 (공유 Docker/볼륨은 유지)'
} catch {
    Write-Warning '기동 실패: 이번 호출이 새로 시작한 소유 프로세스만 정리합니다. 기존 재사용 AI와 Docker/볼륨은 유지합니다.'
    try { & (Join-Path $PSScriptRoot 'stop-triple.ps1') -InvocationId $invocationId }
    catch { Write-Warning '일부 소유 프로세스 정리를 확인하지 못했습니다. stop-triple.ps1과 .runtime 소유 기록을 확인하세요.' }
    throw
} finally { Pop-Location }
