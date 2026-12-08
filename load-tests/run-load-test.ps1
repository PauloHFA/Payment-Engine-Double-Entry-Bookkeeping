param(
    [string]$TargetHost = "host.docker.internal",
    [int]$Port = 8080,
    [int]$TransferThreads = 30,
    [int]$HotThreads = 15,
    [int]$ReplayThreads = 15,
    [int]$ReadThreads = 15,
    [int]$DurationSec = 30,
    [int]$RampUpSec = 5,
    [int]$PoolSize = 10
)

$ErrorActionPreference = "Stop"
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$resultsDir = Join-Path $scriptDir "results"
$reportDir = Join-Path $scriptDir "report"

if (Test-Path $resultsDir) { Remove-Item -Recurse -Force $resultsDir }
if (Test-Path $reportDir) { Remove-Item -Recurse -Force $reportDir }
New-Item -ItemType Directory -Path $resultsDir | Out-Null

Write-Host "Executando JMeter via Docker (alpine/jmeter) contra http://${TargetHost}:${Port}..."
docker run --rm `
    -v "${scriptDir}:/tests" `
    --add-host=host.docker.internal:host-gateway `
    alpine/jmeter:5.6.3 `
    -n -t /tests/coreledger-load-test.jmx `
    -l /tests/results/results.jtl `
    -e -o /tests/report `
    "-Jhost=$TargetHost" `
    "-Jport=$Port" `
    "-JtransferThreads=$TransferThreads" `
    "-JhotThreads=$HotThreads" `
    "-JreplayThreads=$ReplayThreads" `
    "-JreadThreads=$ReadThreads" `
    "-JdurationSec=$DurationSec" `
    "-JrampUpSec=$RampUpSec" `
    "-JpoolSize=$PoolSize"

if ($LASTEXITCODE -ne 0) {
    throw "JMeter finalizou com erro (exit code $LASTEXITCODE)."
}

Write-Host "Relatorio HTML gerado em: $reportDir\index.html"
