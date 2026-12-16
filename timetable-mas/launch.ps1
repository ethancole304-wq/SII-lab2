param(
    [Parameter(Mandatory)][ValidateSet('Demo', 'Server', 'Client')][string] $Mode,
    [string] $ServerAddress,
    [ValidateRange(1,65535)][int] $ClientPort = 1100,
    [ValidateSet('Ask', 'Clean', 'Script')][string] $Scenario = 'Ask',
    [switch] $NoBrowser
)

$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
[Console]::InputEncoding = [Text.UTF8Encoding]::new($false)
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$utf8 = [Text.UTF8Encoding]::new($false)

function Get-Jdk {
    $portable = Join-Path $PSScriptRoot 'runtime'
    $machineArch = if ($env:PROCESSOR_ARCHITEW6432) { $env:PROCESSOR_ARCHITEW6432 } else { $env:PROCESSOR_ARCHITECTURE }
    if ($machineArch -eq 'AMD64' -and (Test-Path -LiteralPath (Join-Path $portable 'bin\javac.exe'))) {
        return $portable
    }
    if ($env:JAVA_HOME -and (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin\javac.exe'))) {
        return $env:JAVA_HOME
    }
    $compiler = Get-Command javac.exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($compiler) {
        $jdk = Split-Path -Parent (Split-Path -Parent $compiler.Source)
        if (Test-Path -LiteralPath (Join-Path $jdk 'bin\java.exe')) { return $jdk }
    }
    throw 'Нужен JDK 8 или новее. Укажите его в JAVA_HOME или распакуйте комплект с Java для Windows x64.'
}

function New-RunDirectory([string] $Name) {
    $stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
    $suffix = [Guid]::NewGuid().ToString('N').Substring(0, 6)
    $directory = Join-Path $PSScriptRoot "$Name\$stamp-$suffix"
    New-Item -ItemType Directory -Path $directory | Out-Null
    return $directory
}

function New-JavaProcess([string] $Class, [string[]] $Options, [switch] $Redirect) {
    $config = [Diagnostics.ProcessStartInfo]::new()
    $config.FileName = $java
    $config.WorkingDirectory = $PSScriptRoot
    $config.UseShellExecute = $false
    $config.CreateNoWindow = $Redirect.IsPresent
    $config.RedirectStandardInput = $Redirect.IsPresent
    $config.RedirectStandardOutput = $Redirect.IsPresent
    $config.RedirectStandardError = $Redirect.IsPresent
    $arguments = @('-Dfile.encoding=UTF-8', '-Dstdin.encoding=UTF-8', '-cp', 'bin;lib\jade.jar', "timetable.$Class") + $Options
    # Аргументы формируются из IPv4-адресов, портов и путей к файлам.
    $config.Arguments = ($arguments | ForEach-Object { '"' + $_ + '"' }) -join ' '
    return [Diagnostics.Process]::Start($config)
}

function Start-LoggedJava([string] $Class, [string[]] $Options, [string] $LogName) {
    $access = [IO.FileAccess]::Write
    $mode = [IO.FileMode]::CreateNew
    $share = [IO.FileShare]::Read
    $async = [IO.FileOptions]::Asynchronous
    $stdout = [IO.FileStream]::new("$LogName.log", $mode, $access, $share, 1, $async)
    $stderr = $null
    try {
        $stderr = [IO.FileStream]::new("$LogName-errors.log", $mode, $access, $share, 1, $async)
        $child = New-JavaProcess $Class $Options -Redirect
        return @{
            Process = $child; Output = $stdout; Errors = $stderr
            CopyOutput = $child.StandardOutput.BaseStream.CopyToAsync($stdout)
            CopyErrors = $child.StandardError.BaseStream.CopyToAsync($stderr)
        }
    } catch {
        $stdout.Dispose()
        if ($stderr) { $stderr.Dispose() }
        if ($child) {
            if (!$child.HasExited) { $child.Kill() }
            $child.Dispose()
        }
        throw
    }
}

function Close-LoggedJava($Child) {
    if (!$Child) { return }
    try {
        if (!$Child.Process.HasExited) { $Child.Process.Kill() }
        $Child.Process.WaitForExit()
        [void]$Child.CopyOutput.GetAwaiter().GetResult()
        [void]$Child.CopyErrors.GetAwaiter().GetResult()
    } finally {
        $Child.Output.Dispose()
        $Child.Errors.Dispose()
        $Child.Process.Dispose()
    }
}

function Send-Command($Child, [string] $Command) {
    $bytes = $utf8.GetBytes($Command + [char]10)
    $inputStream = $Child.Process.StandardInput.BaseStream
    $inputStream.Write($bytes, 0, $bytes.Length)
    $inputStream.Flush()
}

function Wait-Publication($Child, [string] $Log, [int] $Count) {
    $limit = [Diagnostics.Stopwatch]::StartNew()
    while ($limit.Elapsed.TotalSeconds -lt 120) {
        if ($Child.Process.HasExited) { throw "Сервер завершился. Журнал — $Log" }
        $text = Get-Content -LiteralPath $Log -Raw -Encoding UTF8
        if ($text -and $text.Contains('[dispatcher] ошибка расчёта:')) { throw "Агенты прервали расчёт. Журнал — $Log" }
        if ($text -and [regex]::Matches($text, 'результат записан в ').Count -ge $Count -and
            ($Count -gt 2 -or $text.Contains('готово. Команды'))) { return }
        Start-Sleep -Milliseconds 250
    }
    throw "Расписание не сформировано за 120 секунд. Журнал — $Log"
}

function Confirm-Schedule([string] $Directory) {
    $text = Get-Content -LiteralPath (Join-Path $Directory 'schedule.txt') -Raw -Encoding UTF8
    if (!$text.Contains('Проверка жёстких ограничений: нарушений нет')) {
        throw "РАСПИСАНИЕ НЕ ПРОШЛО ПРОВЕРКУ. Откройте schedule.txt в $Directory"
    }
    if (!(Test-Path -LiteralPath (Join-Path $Directory 'schedule.html'))) {
        throw "Сервер не записал schedule.html в $Directory"
    }
    if (!(Test-Path -LiteralPath (Join-Path $Directory 'parallelism.csv'))) {
        throw "Сервер не записал интервалы работы агентов в $Directory"
    }
}

function Select-Scenario {
    if ($Scenario -ne 'Ask') { return $Scenario }
    Write-Host ''
    Write-Host 'Выберите режим:'
    Write-Host '  1 — чистое расписание: незапланированные ситуации вводите сами на сайте или в окне сервера'
    Write-Host '  2 — готовый сценарий: четыре сбоя из data\incidents.txt и общая оптимизация'
    while ($true) {
        $answer = (Read-Host 'Режим (1 или 2)').Trim()
        if ($answer -eq '1') { return 'Clean' }
        if ($answer -eq '2') { return 'Script' }
    }
}

function Test-Site([string] $Url) {
    try {
        $request = [Net.WebRequest]::Create($Url)
        $request.Timeout = 1500
        $request.GetResponse().Close()
        return $true
    } catch { return $false }
}

function Wait-Site($Server, [string] $Url) {
    $limit = [Diagnostics.Stopwatch]::StartNew()
    while ($limit.Elapsed.TotalSeconds -lt 180) {
        if ($Server.HasExited) { throw 'Сервер завершился во время расчёта.' }
        if (Test-Site $Url) { return }
        Start-Sleep -Milliseconds 500
    }
    throw 'Расписание не сформировано за 180 секунд.'
}

function Invoke-Deanery([string] $Directory, [int] $Port, [string] $Source, [string] $LogName) {
    $report = Join-Path $Directory 'consultations.txt'
    $deanery = Start-LoggedJava 'Deanery' @('-port', $Port, '-source', $Source, '-out', $report) $LogName
    try {
        if (!$deanery.Process.WaitForExit(45000)) { throw "Деканат не ответил за 45 секунд. Журнал — $LogName.log" }
        if ($deanery.Process.ExitCode -ne 0 -or !(Test-Path -LiteralPath $report)) {
            throw "Деканат не сформировал консультации. Журнал — $LogName.log"
        }
    } finally { Close-LoggedJava $deanery }
}

function Get-DemoPorts {
    $listeners = @()
    try {
        foreach ($i in 1..3) {
            $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
            $listener.Start()
            $listeners += $listener
        }
        return @($listeners | ForEach-Object { $_.LocalEndpoint.Port })
    } finally {
        foreach ($listener in $listeners) { $listener.Stop() }
    }
}

function Invoke-Demo {
    $directory = New-RunDirectory 'demo'
    $baseline = Join-Path $directory 'baseline'
    $serverLog = Join-Path $directory 'server'
    $jadePort, $exchangePort, $deaneryPort = Get-DemoPorts
    $source = "http://127.0.0.1:$exchangePort/availability"
    Write-Host "Формирую исходное расписание. Результаты — $directory"
    $server = Start-LoggedJava 'Server' @('-with-client', '-port', $jadePort, '-exchange-port', $exchangePort,
        '-out', $directory) $serverLog
    try {
        Wait-Publication $server "$serverLog.log" 2
        Confirm-Schedule $baseline
        Invoke-Deanery $baseline $deaneryPort $source (Join-Path $directory 'deanery-baseline')
        $count = 2
        foreach ($line in (Get-Content -LiteralPath 'data\incidents.txt' -Encoding UTF8)) {
            $command = $line.Trim()
            if (!$command -or $command.StartsWith('#')) { continue }
            Write-Host "Выполняю $command"
            Send-Command $server $command
            Wait-Publication $server "$serverLog.log" (++$count)
        }
        Confirm-Schedule $directory
        Invoke-Deanery $directory $deaneryPort $source (Join-Path $directory 'deanery-final')
        Send-Command $server 'exit'
        if (!$server.Process.WaitForExit(15000)) { throw "Сервер не завершил работу. Журнал — $serverLog.log" }
        if ($server.Process.ExitCode -ne 0) { throw "Ошибка завершения сервера. Журнал — $serverLog.log" }
    } finally { Close-LoggedJava $server }
    Write-Host "Готово. Консультации — $directory\consultations.txt и в разделе «Консультации деканата» schedule.html"
    if (!$NoBrowser) { Invoke-Item -LiteralPath (Join-Path $directory 'schedule.html') }
}

function Invoke-Interactive {
    $directory = New-RunDirectory 'demo'
    $jadePort, $exchangePort, $deaneryPort = Get-DemoPorts
    $site = "http://127.0.0.1:$exchangePort/"
    Write-Host "Чистое расписание. Результаты — $directory"
    Write-Host "После расчёта откроется сайт $site с формой незапланированных ситуаций."
    Write-Host 'Команды можно вводить и в этом окне: room-off K303 ВТ, teacher-sick belova ВТ, group-off PRO303 СР, optimize, деканат, exit.'
    $server = New-JavaProcess 'Server' @('-with-client', '-port', $jadePort, '-exchange-port', $exchangePort, '-out', $directory)
    try {
        Wait-Site $server ($site + 'availability')
        Invoke-Deanery (Join-Path $directory 'baseline') $deaneryPort ($site + 'availability') (Join-Path $directory 'deanery-baseline')
        Copy-Item -LiteralPath (Join-Path $directory 'baseline\consultations.txt') -Destination $directory
        Write-Host "Расписание готово: $site Для выхода введите exit."
        if (!$NoBrowser) { Start-Process $site }
        $server.WaitForExit()
    } finally {
        if (!$server.HasExited) { $server.Kill(); $server.WaitForExit() }
        $server.Dispose()
    }
}

function Convert-IPv4([string] $Address) {
    $parsed = [Net.IPAddress]::None
    if ($Address -notmatch '^\d{1,3}(\.\d{1,3}){3}$' -or
        ![Net.IPAddress]::TryParse($Address, [ref]$parsed) -or
        $parsed.ToString() -ne $Address -or $parsed.Equals([Net.IPAddress]::Any) -or $parsed.Equals([Net.IPAddress]::Broadcast)) {
        throw "Введите IPv4-адрес в виде 192.168.1.10. Получено — $Address"
    }
    return $parsed
}

function Get-LanAddress {
    $physical = @(Get-NetAdapter -Physical | Where-Object Status -eq 'Up' | Select-Object -ExpandProperty ifIndex)
    $addresses = @(Get-NetIPAddress -AddressFamily IPv4 -AddressState Preferred |
        Where-Object { $_.IPAddress -notmatch '^(127\.|169\.254\.)' })
    $active = @($addresses | Where-Object { $_.InterfaceIndex -in $physical })
    if ($active.Count -eq 1) { return $active[0].IPAddress }
    if ($active.Count -gt 1) { $addresses = $active }
    if ($addresses.Count -eq 1) { return $addresses[0].IPAddress }
    $addresses | ForEach-Object { Write-Host "$($_.IPAddress)  $($_.InterfaceAlias)" }
    return (Read-Host 'Введите IPv4 этого компьютера в локальной сети').Trim()
}

function Test-TcpPort([Net.IPAddress] $Address, [int] $Port) {
    $socket = [Net.Sockets.TcpClient]::new()
    try { return $socket.ConnectAsync($Address, $Port).Wait(300) -and $socket.Connected }
    catch { return $false }
    finally { $socket.Dispose() }
}

function Wait-TcpPort($Server, [Net.IPAddress] $Address, [int] $Port) {
    for ($attempt = 0; $attempt -lt 40; $attempt++) {
        if ($Server.HasExited) { throw 'Сервер завершился во время запуска.' }
        if (Test-TcpPort $Address $Port) { return }
        Start-Sleep -Milliseconds 250
    }
    throw "Сервер не открыл порт $Port."
}

function Invoke-NetworkServer {
    $choice = if ($ServerAddress) { $ServerAddress } else { Get-LanAddress }
    $address = Convert-IPv4 $choice
    if ($choice -notin @(Get-NetIPAddress -AddressFamily IPv4 | Select-Object -ExpandProperty IPAddress)) {
        throw "Адрес $choice отсутствует на этом компьютере."
    }
    if (Test-TcpPort $address 1099) { throw "TCP-порт 1099 уже используется на $choice." }
    if (Test-TcpPort $address 8088) { throw "TCP-порт 8088 для сайта уже используется на $choice." }
    $directory = New-RunDirectory 'network'
    $site = "http://${choice}:8088/"
    Write-Host "Адрес для второго компьютера — $choice"
    Write-Host "Результаты появятся в $directory"
    Write-Host "После расчёта откроется сайт $site с формой незапланированных ситуаций."
    Write-Host 'Введите exit в этом окне для остановки сервера и клиентов.'
    $options = @('-local', $choice, '-out', $directory, '-exchange-port', '8088')
    if ($Scenario -eq 'Script') { $options += @('-incidents', 'data\incidents.txt') }
    $main = New-JavaProcess 'Server' $options
    $rooms = $null
    $opened = $false
    try {
        Wait-TcpPort $main $address 1099
        $rooms = Start-LoggedJava 'Client' @('-host', $choice, '-local', $choice, '-agents', 'rooms',
            '-name', 'rooms-client') (Join-Path $directory 'rooms-client')
        while (!$main.WaitForExit(500)) {
            if (!$opened -and (Test-Site ($site + 'availability'))) {
                $opened = $true
                Write-Host "Расписание готово: $site"
                if (!$NoBrowser) { Start-Process $site }
            }
            if ($rooms.Process.HasExited) {
                # При штатном завершении JADE клиент выходит раньше главного контейнера.
                if (!$main.WaitForExit(12000)) { throw "Клиент аудиторий завершился. Журнал — $directory\rooms-client.log" }
                break
            }
        }
        if ($main.ExitCode -ne 0) { throw "Сервер завершился с кодом $($main.ExitCode)." }
    } finally {
        if (!$main.HasExited) { $main.Kill(); $main.WaitForExit() }
        Close-LoggedJava $rooms
        $main.Dispose()
    }
}

function Invoke-NetworkClient {
    $choice = if ($ServerAddress) { $ServerAddress } else { (Read-Host 'Введите IP, показанный на первом компьютере').Trim() }
    $server = Convert-IPv4 $choice
    if (!(Test-TcpPort $server 1099)) { throw "Сервер $choice недоступен на TCP-порту 1099." }
    # UDP Connect выбирает локальный интерфейс по таблице маршрутизации без отправки пакета.
    $route = [Net.Sockets.UdpClient]::new()
    try {
        $route.Connect($server, 1099)
        $local = $route.Client.LocalEndPoint.Address.ToString()
    } finally { $route.Dispose() }
    Write-Host "Подключаю клиент с адреса $local к $choice"
    & $java '-Dfile.encoding=UTF-8' -cp 'bin;lib\jade.jar' timetable.Client -host $choice -local $local -local-port $ClientPort -agents 'teachers,groups' -name 'people-client'
    if ($LASTEXITCODE -ne 0) { throw "Клиент завершился с кодом $LASTEXITCODE." }
}

try {
    $env:JAVA_HOME = Get-Jdk
    $java = Join-Path $env:JAVA_HOME 'bin\java.exe'
    if (!(Test-Path -LiteralPath $java)) { throw "В JDK отсутствует java.exe. Проверьте $env:JAVA_HOME." }
    if ($Mode -ne 'Client') { $Scenario = Select-Scenario }
    Write-Host 'Собираю проект…'
    & (Join-Path $PSScriptRoot 'build.bat')
    if ($LASTEXITCODE -ne 0) { throw 'Сборка завершилась с ошибкой.' }
    switch ($Mode) {
        'Demo' { if ($Scenario -eq 'Clean') { Invoke-Interactive } else { Invoke-Demo } }
        'Server' { Invoke-NetworkServer }
        'Client' { Invoke-NetworkClient }
    }
    exit 0
} catch {
    Write-Host "Ошибка. $($_.Exception.Message)" -ForegroundColor Red
    exit 1
}
