# Windows PowerShell 5.1. Play.bat and Stop.bat use the same per-workspace lock.
param([Parameter(Mandatory)][ValidateSet('Play', 'Stop')][string]$Action)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$runtime = Join-Path $root '.gradle\pokerbaby'
$stateFile = Join-Path $runtime 'server.json'
$stdout = Join-Path $runtime 'server.log'
$stderr = Join-Path $runtime 'error.log'
$mainClass = 'io.pokerbaby.web.PokerBabyWeb'

function Get-TableProcess {
    if (!(Test-Path -LiteralPath $stateFile)) { return }
    $saved = Get-Content -LiteralPath $stateFile -Raw | ConvertFrom-Json
    $process = Get-Process -Id ([int]$saved.processId) -ErrorAction SilentlyContinue
    if (!$process -or $process.ProcessName -ne 'java') { return }
    # Keep a process handle open and check both creation time and the per-launch marker.
    $null = $process.Handle
    if ($process.StartTime.ToUniversalTime().Ticks.ToString() -ne $saved.started) { return }
    $info = Get-CimInstance Win32_Process -Filter "ProcessId = $($process.Id)"
    $marker = [guid]::Parse($saved.token).ToString()
    if (!$info.CommandLine -or !$info.CommandLine.Contains("-Dpokerbaby.launcher=$marker ") -or
            !($info.CommandLine + ' ').Contains(" $mainClass ")) {
        throw 'Не удалось подтвердить, что процесс запущен через Play.bat. Остановка отменена.'
    }
    return $process
}

function Stop-TableProcess($process) {
    if (!$process.HasExited) { $process.Kill() }
    if (!$process.WaitForExit(5000)) { throw 'Сервер PokerBaby не остановился за 5 секунд.' }
    Remove-Item -LiteralPath $stateFile -ErrorAction SilentlyContinue
}

function Wait-TableReady($process) {
    $timer = [Diagnostics.Stopwatch]::StartNew()
    while (!$process.HasExited -and $timer.Elapsed.TotalSeconds -lt 15) {
        $message = Get-Content -LiteralPath $stdout -Raw -Encoding UTF8
        if ($message -match '(?m)^PokerBaby: http://localhost:([0-9]+)\s*$') {
            $port = [int]$Matches[1]
            # Probe a static asset so checking readiness never creates a browser session.
            $request = [Net.HttpWebRequest]::Create("http://127.0.0.1:$port/")
            $request.Proxy = $null
            $request.AllowAutoRedirect = $false
            $request.Timeout = 1500
            try {
                $response = $request.GetResponse()
                try {
                    if ([int]$response.StatusCode -eq 200 -and !$process.HasExited) {
                        return "http://localhost:$port/"
                    }
                } finally { $response.Dispose() }
            } catch [Net.WebException] {
                if ($_.Exception.Response) { $_.Exception.Response.Dispose() }
            }
        }
        Start-Sleep -Milliseconds 150
    }
}

function Start-TableServer {
    Write-Host 'Готовим стол PokerBaby... При первом запуске Gradle может загружать зависимости.'
    & .\gradlew.bat :poker-engine-web:prepareTable --quiet --console=plain
    if ($LASTEXITCODE -ne 0) { throw 'Сборка не удалась. Подробности в сообщениях Gradle выше.' }
    $java = Get-Content -LiteralPath 'poker-engine-web\build\launcher\java.txt' -Raw -Encoding UTF8
    $libs = 'poker-engine-web\build\install\poker-engine-web\lib\*'
    # Leave port selection to PokerBabyWeb so Play, Gradle and F5 use the same default.
    $token = [guid]::NewGuid().ToString()
    $arguments = @("-Dpokerbaby.launcher=$token", '-Dfile.encoding=UTF-8',
        '-Dsun.net.httpserver.disableHostValidation=true', '-cp', $libs, $mainClass)
    $process = Start-Process -FilePath $java -ArgumentList $arguments -WorkingDirectory $root `
        -WindowStyle Hidden -PassThru -RedirectStandardOutput $stdout -RedirectStandardError $stderr
    try {
        $started = $process.StartTime.ToUniversalTime().Ticks.ToString()
        @{processId=$process.Id; started=$started; token=$token} |
            ConvertTo-Json | Set-Content -LiteralPath $stateFile -Encoding ASCII
        $url = Wait-TableReady $process
        if (!$url) { throw "Не удалось запустить PokerBaby. Журнал ошибок в $stderr" }
        return $url
    } catch {
        Stop-TableProcess $process
        throw
    }
}

Push-Location -LiteralPath $root
try {
    $null = [IO.Directory]::CreateDirectory($runtime)
    $lockPath = Join-Path $runtime 'launcher.lock'
    try {
        $lock = [IO.File]::Open($lockPath, 'OpenOrCreate', 'ReadWrite', 'None')
    } catch [IO.IOException] {
        throw 'Другая команда PokerBaby ещё выполняется. Дождитесь её завершения.'
    }
    $server = Get-TableProcess
    if ($Action -eq 'Stop') {
        if ($server) {
            Stop-TableProcess $server
            Write-Host 'Сервер PokerBaby остановлен.'
        } else {
            Write-Host 'Сервер PokerBaby уже остановлен.'
        }
    } else {
        if ($server) {
            $address = Wait-TableReady $server
            if (!$address) { throw 'Сервер не отвечает. Запустите Stop.bat, затем Play.bat.' }
        } else {
            $address = Start-TableServer
        }
        Write-Host "PokerBaby: $address"
        if (!$env:POKERBABY_NO_BROWSER) {
            try { Start-Process -FilePath $address }
            catch { throw "Сервер запущен. Откройте в браузере $address" }
        }
    }
} catch {
    Write-Host $_.Exception.Message -ForegroundColor Red
    exit 1
} finally {
    if ($lock) { $lock.Dispose() }
    Pop-Location
}
