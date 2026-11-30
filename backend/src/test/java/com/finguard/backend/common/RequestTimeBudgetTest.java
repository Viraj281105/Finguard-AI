package com.finguard.backend.common;

import com.finguard.backend.common.error.GlobalExceptionHandler;
import com.finguard.backend.intelligence.events.MonthlySummaryService;
import com.finguard.backend.ledger.transactions.TransactionService;
import com.finguard.backend.privacy.service.PrivacyService;
import com.finguard.backend.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.method.annotation.ExceptionHandlerMethodResolver;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A request must not wait on the database without limit (KI-065). The shipped budgets are checked first, then that they
 * are really enforced (with one-second budgets so the test stays quick).
 */
@TestPropertySource(properties = {"spring.transaction.default-timeout=1s", "spring.jdbc.template.query-timeout=1s"})
class RequestTimeBudgetTest extends IntegrationTest {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private Environment environment;

    @Autowired
    private MonthlySummaryService summaries;

    @Test
    void theApplicationShipsWithDatabaseBudgets() throws Exception {
        var shipped = new java.util.Properties();
        try (var in = getClass().getResourceAsStream("/application.properties")) {
            shipped.load(in);
        }
        assertThat(shipped.getProperty("spring.transaction.default-timeout")).isEqualTo("${APP_TRANSACTION_TIMEOUT:20s}");
        assertThat(shipped.getProperty("spring.jdbc.template.query-timeout")).isEqualTo("${APP_QUERY_TIMEOUT:15s}");
        assertThat(environment.getProperty("spring.transaction.default-timeout")).isEqualTo("1s");
    }

    @Test
    void aSlowStatementOutsideATransactionIsCancelled() {
        long started = System.nanoTime();

        assertThatThrownBy(() -> jdbc.execute("select pg_sleep(8)")).isInstanceOf(DataAccessException.class);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
    }

    @Test
    void aSlowStatementInsideATransactionIsCancelled() {
        long started = System.nanoTime();

        assertThatThrownBy(() -> new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> jdbc.execute("select pg_sleep(8)")))
                .isInstanceOfAny(DataAccessException.class, TransactionTimedOutException.class);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
    }

    @Test
    void bulkWorkHasItsOwnLongerBudget() throws Exception {
        for (var method : new java.lang.reflect.Method[] {
                TransactionService.class.getMethod("saveAll", java.util.List.class),
                TransactionService.class.getMethod("applyAutomaticCategories", String.class, java.util.Map.class),
                PrivacyService.class.getMethod("executeHardDelete", String.class, String.class)}) {
            assertThat(method.getAnnotation(Transactional.class).timeout()).as(method.getName()).isEqualTo(120);
        }
    }

    @Test
    void rebuildingTheSummaryMayWaitLongerThanARequestStatement() throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> blocker = CompletableFuture.runAsync(() -> {
            var longTransaction = new TransactionTemplate(transactionManager);
            longTransaction.setTimeout(30);
            longTransaction.executeWithoutResult(status -> {
                jdbc.execute("lock table transactions in access exclusive mode");
                locked.countDown();
                jdbc.execute("select pg_sleep(2.5)"); // longer than the one-second budget of this test
            });
        });
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

        summaries.rebuildAll(); // listing the whole ledger is bulk work

        blocker.get(10, TimeUnit.SECONDS);
    }

    @Test
    void anExpiredTransactionIsReportedAsTemporarilyUnavailableNotAsAServerBug() {
        var handler = new ExceptionHandlerMethodResolver(GlobalExceptionHandler.class)
                .resolveMethod(new TransactionTimedOutException("deadline reached"));

        assertThat(handler).isNotNull();
        assertThat(handler.getName()).isEqualTo("handleDatabaseUnavailable");
    }
}
