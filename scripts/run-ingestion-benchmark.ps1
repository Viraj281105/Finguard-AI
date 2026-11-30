# Run FinGuard-AI Ingestion Benchmark (S2-01)
# Measures p50/p95/p99 latency, throughput, heap, and GC pauses across 1x, 10x, and 100x loads.

$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$backendDir = Join-Path $scriptDir "..\backend"

Write-Host "Running FinGuard-AI Ingestion Benchmark (Java 21)..." -ForegroundColor Cyan

Push-Location $backendDir
try {
    .\mvnw test "-Dtest=IngestionBenchmarkTest"
} finally {
    Pop-Location
}
