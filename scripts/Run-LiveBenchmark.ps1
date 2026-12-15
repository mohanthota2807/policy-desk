$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
Push-Location $projectRoot
try {
    if (!$env:JAVA_HOME) { $env:JAVA_HOME = Split-Path (Split-Path (Get-Command javac).Source) }
    $env:AI_MODEL = if ($env:GEMINI_MODEL) { $env:GEMINI_MODEL } else { 'gemini-3.1-flash-lite' }
    $env:AI_INPUT_PRICE = $env:GEMINI_INPUT_PRICE
    $env:AI_OUTPUT_PRICE = $env:GEMINI_OUTPUT_PRICE
    $env:AI_CURRENCY = 'USD'
    if ($env:AI_MODEL -eq 'gemini-3.1-flash-lite') {
        if (!$env:AI_INPUT_PRICE) { $env:AI_INPUT_PRICE = '0.00025' }
        if (!$env:AI_OUTPUT_PRICE) { $env:AI_OUTPUT_PRICE = '0.00150' }
    }
    if (!$env:AI_INPUT_PRICE -or !$env:AI_OUTPUT_PRICE) { throw 'Set per-1000 token rates for the selected model.' }
    $prompted = !$env:GEMINI_API_KEY
    if ($prompted) {
        $secret = Read-Host 'Gemini API key for this billed 20-question comparison' -AsSecureString
        $env:GEMINI_API_KEY = [Net.NetworkCredential]::new('', $secret).Password
    }
    if (!$env:GEMINI_API_KEY) { throw 'No key provided.' }
    $started = Get-Date
    $progressPath = Join-Path $projectRoot 'gemini-semantic-progress.log'
    'Starting Gemini benchmark with pgvector' | Set-Content -Encoding UTF8 $progressPath
    & .\mvnw.cmd -B -ntp '-Dspring.profiles.active=pgvector,redis' '-Dtest=OptimizationBenchmarkTest' '-Dbenchmark.provider=gemini' test |
        ForEach-Object {
            if ($_ -match '^(Gemini (BASELINE|OPTIMIZED|HTTP)|Completed (BASELINE|OPTIMIZED)|.*ApiFailure[: ]+Gemini |.*BUILD (SUCCESS|FAILURE))') {
                Add-Content -Encoding UTF8 -Path $progressPath -Value $_
            }
            Write-Host $_
        }
    $failed = $LASTEXITCODE -ne 0
    $file = Get-Item target/optimization-live.md -ErrorAction SilentlyContinue
    if (!$file -or $file.LastWriteTime -lt $started) { throw 'Incomplete benchmark. README unchanged.' }
    $verdict = if ($failed) { 'Replay completed with failed assertions. Review the mismatches below.' } else { 'Both modes passed all assertions.' }
    $report = Get-Content target/optimization-live.md -Raw -Encoding UTF8
    if ($report -notmatch 'Provider mode: GEMINI.*20 turns') { throw 'Unexpected benchmark output.' }
    $path = (Resolve-Path README.md).Path
    $before = [IO.File]::ReadAllText($path)
    $block = "<!-- live-start -->`n## Live Gemini and pgvector results`n`nModel $env:AI_MODEL, $(Get-Date -Format yyyy-MM-dd). Gemini generation counts include thinking. Input and estimated cost include estimated query embedding tokens. One-time indexing and unconfirmed reservations are excluded. $verdict`n`n" + ($report -replace '^# Baseline vs. optimized\s*','') + "<!-- live-end -->"
    $after = [regex]::Replace($before,'(?s)<!-- live-start -->.*?<!-- live-end -->',{param($match) $block})
    if ($after -eq $before) { Write-Host 'README already current or markers missing.' }
    else { [IO.File]::WriteAllText($path, $after, [Text.UTF8Encoding]::new($false)) }
    if ($failed) { throw 'Completed replay recorded with failing checks.' }
} finally {
    if ($prompted) { $env:GEMINI_API_KEY = $null }
    Pop-Location
}
