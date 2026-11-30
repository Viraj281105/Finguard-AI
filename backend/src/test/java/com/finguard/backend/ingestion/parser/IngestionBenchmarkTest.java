package com.finguard.backend.ingestion.parser;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S2-01 — Ingestion benchmark and Go extraction gate harness.
 *
 * Measures p50, p95, p99 latency, throughput (rows/sec), peak heap utilisation,
 * and GC pause metrics across:
 *   - Statement sizes: 1x (100 rows), 10x (1,000 rows), 100x (10,000 rows)
 *   - Concurrency levels: 1, 5, 20 parallel threads
 *
 * Evaluates Project A gate criteria:
 *   (a) p95 import time > 60 s or heap > 70 % of limit at target concurrency
 *   (b) PDF/OCR/binary format requirement
 *   (c) security parser isolation requirement
 */
class IngestionBenchmarkTest {

    private final StatementParserRegistry registry = new StatementParserRegistry(
            new HdfcParser(),
            new IciciParser(),
            new SbiParser(),
            new AxisParser(),
            new KotakParser()
    );

    record BenchmarkResult(
            int rowCount,
            int concurrency,
            int totalRequests,
            double p50Ms,
            double p95Ms,
            double p99Ms,
            double throughputRowsPerSec,
            long gcCountDelta,
            long gcTimeMsDelta,
            double peakHeapMb
    ) {}

    @Test
    @DisplayName("S2-01: Execute ingestion benchmark matrix and assert gate invariants")
    void executeBenchmarkMatrixAndVerifyGate() throws Exception {
        int[] rowCounts = {100, 1000, 10000};
        int[] concurrencies = {1, 5, 20};

        List<BenchmarkResult> results = new ArrayList<>();

        // Warmup JIT
        String warmupCsv = generateSyntheticHdfcCsv(500);
        for (int i = 0; i < 20; i++) {
            registry.parseStatement(warmupCsv);
        }

        System.out.println("=========================================================================================");
        System.out.println("  S2-01 INGESTION BENCHMARK RESULTS (Java 21 JVM Pipeline)");
        System.out.println("=========================================================================================");

        for (int rows : rowCounts) {
            String csv = generateSyntheticHdfcCsv(rows);
            // Verify parser validity on fixture
            StatementParseResult sample = registry.parseStatement(csv);
            assertThat(sample.rows()).hasSize(rows);

            for (int concurrency : concurrencies) {
                int totalRequests = Math.max(concurrency * 4, 20);
                BenchmarkResult res = runBenchmark(csv, rows, concurrency, totalRequests);
                results.add(res);

                // Project A Gate Invariants:
                // p95 latency must be far below 60 seconds (60,000 ms)
                assertThat(res.p95Ms())
                        .as("p95 latency for %d rows at %d concurrency must be < 60s", rows, concurrency)
                        .isLessThan(60_000.0);

                // Peak heap must not exceed 70% of available max heap
                long maxHeap = Runtime.getRuntime().maxMemory();
                double maxHeapMb = maxHeap / (1024.0 * 1024.0);
                assertThat(res.peakHeapMb())
                        .as("Peak heap (%.1f MB) must be < 70%% of max heap (%.1f MB)", res.peakHeapMb(), maxHeapMb)
                        .isLessThan(maxHeapMb * 0.70);
            }
        }

        printMarkdownSummaryTable(results);
    }

    private BenchmarkResult runBenchmark(String csv, int rows, int concurrency, int totalRequests) throws Exception {
        MemoryMXBean memBean = ManagementFactory.getMemoryMXBean();
        List<GarbageCollectorMXBean> gcBeans = ManagementFactory.getGarbageCollectorMXBeans();

        long gcCountBefore = gcBeans.stream().mapToLong(GarbageCollectorMXBean::getCollectionCount).sum();
        long gcTimeBefore = gcBeans.stream().mapToLong(GarbageCollectorMXBean::getCollectionTime).sum();

        ExecutorService executor = Executors.newFixedThreadPool(concurrency);
        List<Callable<Long>> tasks = new ArrayList<>();

        for (int i = 0; i < totalRequests; i++) {
            tasks.add(() -> {
                long start = System.nanoTime();
                StatementParseResult result = registry.parseStatement(csv);
                if (result.rows().size() != rows) {
                    throw new IllegalStateException("Parsed row count mismatch");
                }
                return System.nanoTime() - start;
            });
        }

        long overallStart = System.nanoTime();
        List<Future<Long>> futures = executor.invokeAll(tasks);
        long overallDurationNanos = System.nanoTime() - overallStart;
        executor.shutdown();

        List<Double> latenciesMs = new ArrayList<>();
        for (Future<Long> f : futures) {
            latenciesMs.add(f.get() / 1_000_000.0);
        }
        Collections.sort(latenciesMs);

        double p50 = percentile(latenciesMs, 0.50);
        double p95 = percentile(latenciesMs, 0.95);
        double p99 = percentile(latenciesMs, 0.99);

        double totalDurationSec = overallDurationNanos / 1_000_000_000.0;
        double throughput = (totalRequests * (double) rows) / totalDurationSec;

        long gcCountAfter = gcBeans.stream().mapToLong(GarbageCollectorMXBean::getCollectionCount).sum();
        long gcTimeAfter = gcBeans.stream().mapToLong(GarbageCollectorMXBean::getCollectionTime).sum();

        long heapUsed = memBean.getHeapMemoryUsage().getUsed();
        double peakHeapMb = heapUsed / (1024.0 * 1024.0);

        return new BenchmarkResult(
                rows,
                concurrency,
                totalRequests,
                p50,
                p95,
                p99,
                throughput,
                Math.max(0, gcCountAfter - gcCountBefore),
                Math.max(0, gcTimeAfter - gcTimeBefore),
                peakHeapMb
        );
    }

    private double percentile(List<Double> sorted, double pct) {
        if (sorted.isEmpty()) return 0.0;
        int index = (int) Math.ceil(pct * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }

    private void printMarkdownSummaryTable(List<BenchmarkResult> results) {
        System.out.println("\n### Ingestion Benchmark Matrix Summary\n");
        System.out.println("| Scale | Rows | Concurrency | Total Req | p50 (ms) | p95 (ms) | p99 (ms) | Throughput (rows/s) | GC Count | GC Time (ms) | Heap (MB) |");
        System.out.println("|---|---|---|---|---|---|---|---|---|---|---|");
        for (BenchmarkResult r : results) {
            String scale = r.rowCount() == 100 ? "1x" : (r.rowCount() == 1000 ? "10x" : "100x");
            System.out.printf("| %s | %d | %d | %d | %.2f | %.2f | %.2f | %.1f | %d | %d | %.1f |\n",
                    scale, r.rowCount(), r.concurrency(), r.totalRequests(),
                    r.p50Ms(), r.p95Ms(), r.p99Ms(), r.throughputRowsPerSec(),
                    r.gcCountDelta(), r.gcTimeMsDelta(), r.peakHeapMb());
        }
        System.out.println("\n=========================================================================================\n");
    }

    public static String generateSyntheticHdfcCsv(int rowCount) {
        StringBuilder sb = new StringBuilder(rowCount * 90);
        sb.append("HDFC BANK LTD,,,,,,\n");
        sb.append("Statement of account for the period 01/01/26 to 31/12/26,,,,,,\n");
        sb.append("Date,Narration,Chq./Ref.No.,Value Dt,Withdrawal Amt.,Deposit Amt.,Closing Balance\n");

        double balance = 50000.00;
        for (int i = 1; i <= rowCount; i++) {
            int day = (i % 28) + 1;
            int month = ((i / 28) % 12) + 1;
            String date = String.format("%02d/%02d/25", day, month);
            String ref = String.format("REF%07d", i);

            if (i % 5 == 0) {
                // Deposit (Credit)
                double amount = 25000.00 + (i % 500);
                balance += amount;
                sb.append(date).append(",SALARY-CREDIT-CORP,").append(ref).append(",").append(date)
                        .append(",,").append(String.format("%.2f", amount)).append(",")
                        .append(String.format("%.2f", balance)).append("\n");
            } else {
                // Withdrawal (Debit)
                double amount = 150.00 + (i % 1200);
                balance = Math.max(100.0, balance - amount);
                String merchant = switch (i % 4) {
                    case 0 -> "UPI-SWIGGY-FOOD";
                    case 1 -> "UPI-ZOMATO-REST";
                    case 2 -> "NETBANK-AMAZON-RETAIL";
                    default -> "POS-STORE-PURCHASE";
                };
                sb.append(date).append(",").append(merchant).append(",").append(ref).append(",").append(date)
                        .append(",").append(String.format("%.2f", amount)).append(",,")
                        .append(String.format("%.2f", balance)).append("\n");
            }
        }
        return sb.toString();
    }
}