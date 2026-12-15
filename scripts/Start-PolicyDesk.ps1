param([switch]$Gemini, [int]$Port = 8082)
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
Push-Location $projectRoot
try {
    $pg = Join-Path $env:LOCALAPPDATA 'PolicyDeskPG'
    $redis = Join-Path $env:LOCALAPPDATA 'PolicyDeskRedis'
    & "$pg\pgsql\bin\pg_isready.exe" -q -h 127.0.0.1 -p 55432
    if ($LASTEXITCODE -ne 0) {
        & "$pg\pgsql\bin\pg_ctl.exe" -D "$pg\data" -l "$pg\postgres.log" -o "-p 55432 -h 127.0.0.1" -w start
        if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL failed to start' }
    }
    $tcp = New-Object System.Net.Sockets.TcpClient
    try { $tcp.Connect('127.0.0.1',56379) }
    catch {
        Start-Process "$redis\redis-server.exe" -ArgumentList 'desk.conf' -WorkingDirectory $redis -WindowStyle Hidden
        Start-Sleep 3
    } finally { $tcp.Dispose() }

    $java = Join-Path (Split-Path (Get-Command javac).Source) 'java.exe'
    $provider = 'local'
    if ($Gemini) {
        $provider = 'gemini'
        if (!$env:GEMINI_API_KEY) {
            $prompted = $true
            $secret = Read-Host 'Gemini API key for embeddings and generation' -AsSecureString
            $env:GEMINI_API_KEY = [Net.NetworkCredential]::new('', $secret).Password
        }
        if (!$env:AI_MODEL) { $env:AI_MODEL = 'gemini-3.1-flash-lite' }
        if ($env:AI_MODEL -eq 'gemini-3.1-flash-lite') {
            if (!$env:AI_INPUT_PRICE) { $env:AI_INPUT_PRICE = '0.00025' }
            if (!$env:AI_OUTPUT_PRICE) { $env:AI_OUTPUT_PRICE = '0.00150' }
        }
    }
    $jar = "target/desk-$Port.jar"
    Copy-Item target/policy-chat-1.0.0.jar $jar
    & $java -jar $jar '--spring.profiles.active=pgvector,redis' "--server.port=$Port" "--ai.provider=$provider"
} finally {
    if ($prompted) { $env:GEMINI_API_KEY = $null }
    Pop-Location
}
