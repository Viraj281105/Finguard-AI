#!/usr/bin/env bash
# Run FinGuard-AI Ingestion Benchmark (S2-01)
# Measures p50/p95/p99 latency, throughput, heap, and GC pauses across 1x, 10x, and 100x loads.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BACKEND_DIR="${SCRIPT_DIR}/../backend"

echo "Running FinGuard-AI Ingestion Benchmark (Java 21)..."

cd "${BACKEND_DIR}"
./mvnw test "-Dtest=IngestionBenchmarkTest"
