package com.finguard.backend.intelligence;

import com.finguard.backend.identity.domain.User;
import com.finguard.backend.identity.domain.UserRepository;
import com.finguard.backend.intelligence.events.AnalyticsRefreshConsumer;
import com.finguard.backend.ledger.transactions.Transaction;
import com.finguard.backend.ledger.transactions.TransactionService;
import com.finguard.backend.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * S2-05 freshness bar: 99 % of events reach the summary within 60 s while 50 statement-sized batches are saved at once.
 * Measures the persistence step of an import (the HTTP upload queue admits far fewer than 50 jobs), on synthetic data
 * and the test database; it is not a production capacity figure.
 */
class AnalyticsRefreshLoadTest extends IntegrationTest {

    private static final int BATCHES = 50;
    private static final int ROWS = 100;

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TransactionService transactions;
    @Autowired
    private UserRepository users;

    @Test
    void fiftyConcurrentBatchesAreSummarisedWithinSixtySeconds() throws Exception {
        List<String> userIds = new ArrayList<>();
        for (int i = 0; i < BATCHES; i++) {
            userIds.add(jdbc.queryForObject("select id from users where email = ?", String.class, registerUser().email()));
        }
        ExecutorService pool = Executors.newFixedThreadPool(BATCHES);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> saves = new ArrayList<>();
        for (String userId : userIds) {
            saves.add(pool.submit(() -> {
                go.await();
                transactions.saveAll(batch(userId));
                return null;
            }));
        }
        long started = System.nanoTime();
        go.countDown();
        for (Future<?> save : saves) {
            save.get(120, TimeUnit.SECONDS); // every batch must be stored
        }
        long savedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();
        pool.shutdown();

        String tenants = String.join(",", Collections.nCopies(BATCHES, "?"));
        Object[] args = userIds.stream().map(id -> "user:" + id).toArray();
        String lagSql = "from event_outbox o join processed_event p on p.event_id = o.id and p.consumer = '"
                + AnalyticsRefreshConsumer.CONSUMER_NAME + "' where o.tenant in (" + tenants + ")";
        await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(500)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("select count(*) " + lagSql, Integer.class, args)).isEqualTo(BATCHES));

        Double p99 = jdbc.queryForObject("select percentile_cont(0.99) within group (order by "
                + "extract(epoch from (p.processed_at - o.occurred_at))) " + lagSql, Double.class, args);
        Integer deadLetters = jdbc.queryForObject("select count(*) from event_dead_letter d join event_outbox o on o.id = d.event_id "
                + "where o.tenant in (" + tenants + ")", Integer.class, args);
        Integer summarised = jdbc.queryForObject("select coalesce(sum(transaction_count), 0) from analytics.monthly_summary "
                + "where user_id in (" + tenants + ")", Integer.class, userIds.toArray());
        System.out.printf("S2-05 load: %d batches x %d rows saved in %d ms; summary lag p99 = %.3f s; dead letters = %d%n",
                BATCHES, ROWS, savedMillis, p99, deadLetters);

        assertThat(p99).isLessThan(60.0);
        assertThat(deadLetters).isZero();
        assertThat(summarised).isEqualTo(BATCHES * ROWS);
    }

    private List<Transaction> batch(String userId) {
        User owner = users.getReferenceById(userId);
        List<Transaction> rows = new ArrayList<>(ROWS);
        for (int i = 0; i < ROWS; i++) {
            Transaction t = new Transaction();
            t.setUser(owner);
            t.setDate(LocalDate.of(2026, 1 + i % 3, 1 + i % 28));
            t.setTitle("load " + i);
            t.setAmount(new BigDecimal("10.00"));
            t.setType(Transaction.TransactionType.EXPENSE);
            t.setSource(Transaction.TransactionSource.IMPORT);
            rows.add(t);
        }
        return rows;
    }
}
