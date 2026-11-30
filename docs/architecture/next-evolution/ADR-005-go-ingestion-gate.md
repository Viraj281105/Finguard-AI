# ADR-005 — Go Ingestion Gateway Extraction Gate Decision

* **Status:** Accepted (2026-11-01)
* **Deciders:** FinGuard-AI Architecture, Performance & Reliability Team
* **Target Stage:** Stage 2 (S2-01 / S2-06)
* **Cross-References:** [docs/performance/2026-11-01-ingestion-benchmark.md](../../performance/2026-11-01-ingestion-benchmark.md), [07-project-catalog.md §Project A](07-project-catalog.md#project-a--go-ingestion-gateway), [08-implementation-roadmap.md §S2-01](08-implementation-roadmap.md#s2-01--ingestion-benchmark-and-extraction-gate--p1--4-d), [11-architecture-decision-records.md §ADR-005](11-architecture-decision-records.md#adr-005--go-reconciler-first-ingestion-extraction-only-behind-a-measured-gate)

---

## 1. Context

In FinGuard-AI's architectural roadmap, Project A proposed extracting bank statement file parsing from the primary Spring Boot JVM application into an unprivileged Go microservice (`statement-normalizer`).

The rationale rested on two hypotheses:
1. **Performance / Resource Starvation:** Parsing massive multi-megabyte bank statements inside the core JVM might trigger CPU starvation, memory bloat, or stop-the-world garbage collection pauses that degrade core transaction processing.
2. **Security Isolation:** Processing untrusted user-uploaded CSV files in a memory-safe, unprivileged container with no database credentials reduces the blast radius of potential parser exploits.

However, extracting a service introduces operational complexity: a second language runtime (Go), container orchestration overhead, cross-service RPC contracts, deployment coordination, and dual-maintenance of statement format rules.

Per Project A and milestone S2-01, an explicit **Extraction Gate** was established:
Extract the parser into Go *only if*:
* **Criterion (a):** p95 import time exceeds 60 s or heap exceeds 70 % of the JVM limit at target concurrency (20 parallel imports) after straightforward Java tuning.
* **Criterion (b):** A complex binary or unparsed document format (such as scanned PDF, image OCR, or proprietary binary formats) is accepted into the product roadmap.
* **Criterion (c):** A formal security audit specifically identifies an exploitable parser vulnerability necessitating unprivileged sandboxed process isolation.

---

## 2. Decision

**We defer extraction of the ingestion parser into Go. The statement parsing pipeline remains in Java 21 within the core Spring Boot application.**

Conditional milestone **S2-06 (Go statement worker)** is deferred indefinitely until one of the explicit revisit triggers is satisfied.

**Scope of Go in FinGuard-AI:**
Go will still be introduced in milestone **S2-02 (Go reconciler)** as an independent, read-only operational auditing tool. The reconciler validates ledger invariants and zero-delta calculations directly against PostgreSQL using a read-only role, where its standalone binary nature and minimal footprint provide genuine architectural value without adding microservice hops to the user path.

---

## 3. Empirical Evidence

The decision is grounded in empirical benchmark data gathered using the reproducible benchmark harness in `backend/src/test/java/com/finguard/backend/ingestion/parser/IngestionBenchmarkTest.java` (documented in [docs/performance/2026-11-01-ingestion-benchmark.md](../../performance/2026-11-01-ingestion-benchmark.md)):

1. **Latency:**
   * At 1× load (100 rows, 20 concurrent threads), p95 latency is **25.75 ms**.
   * At 10× load (1,000 rows, 20 concurrent threads), p95 latency is **180.39 ms**.
   * At 100× stress load (10,000 rows, 20 concurrent threads = 800,000 parsed rows), p95 latency is **1,680.07 ms (1.68 s)**.
   * *Threshold comparison:* Measured 1.68 s is **35× lower** than the 60 s failure threshold.
2. **Throughput:**
   * Sustained throughput ranges between **50,000 and 216,400 rows/second**.
3. **Memory & Garbage Collection:**
   * Under peak stress (20 concurrent 10,000-row statement parses), peak heap usage is ~1,013 MB.
   * Total GC pause duration across the entire 800,000-row stress test was **92 ms** across 9 G1 collection cycles.
4. **Current Formats:**
   * FinGuard-AI strictly ingests CSV files for HDFC, ICICI, SBI, Axis, and Kotak banks. No binary or OCR parsing is currently required.

---

## 4. Consequences & Trade-offs

### Positive
* **Operational Simplicity:** Eliminates the need to build, package, test, monitor, and deploy a second service (`statement-normalizer`).
* **Zero Format Drift:** Prevents rule drift between Java and Go implementations of CSV column mapping, Indian currency formatting, and edge-case date handling.
* **Lower Latency:** Avoids network serialization, HTTP/gRPC overhead, and JSON Lines marshalling between services.
* **Engineering Velocity:** The team can direct focus toward high-value event-driven intelligence (S2-05) and reconciliation (S2-02).

### Negative / Mitigations
* **JVM Parser Proximity:** The CSV parser executes within the same process boundary as database connection pools.
  * *Mitigation:* The CSV parser is strictly header-driven and bounded (`MAX_TITLE_LENGTH`, line limits, row limits, `CsvSupport.requirePlausible` date constraints). Uploaded files are capped at 5 MB by reverse proxy and Spring configuration.

---

## 5. Revisit Triggers

This decision will be formally revisited if any of the following conditions occur:
1. Product expands into PDF statement parsing, camera receipts, or OCR text recognition.
2. Production metrics reflect p95 statement import times exceeding 30 s over a continuous 7-day period.
3. Third-party penetration testing or compliance standards require physical sandboxing of untrusted user uploads.
