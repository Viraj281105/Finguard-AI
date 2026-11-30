package com.finguard.backend.intelligence;

import com.finguard.backend.common.events.OutboxEventService;
import com.finguard.backend.intelligence.events.AnalyticsRefreshConsumer;
import com.finguard.backend.intelligence.events.MonthlySummaryService;
import com.finguard.backend.intelligence.service.AnalyticsService;
import com.finguard.backend.ledger.transactions.AutomaticCategory;
import com.finguard.backend.ledger.transactions.Transaction.CategorySource;
import com.finguard.backend.ledger.transactions.TransactionCategory;
import com.finguard.backend.ledger.transactions.TransactionService;
import com.finguard.backend.privacy.service.PrivacyService;
import com.finguard.backend.support.IntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * S2-05: the derived table {@code analytics.monthly_summary} follows the ledger through domain events, using exactly the
 * definitions of the analytics API, and survives duplicate delivery, replay, concurrency and account deletion.
 */
class AnalyticsRefreshConsumerTest extends IntegrationTest {

    private static final String FIGURES = "select month, income, gross_expenses, refunds, expenses, net_cash_flow, "
            + "savings_rate, transaction_count from analytics.monthly_summary where user_id = ? order by month";

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private OutboxEventService outbox;
    @Autowired
    private MonthlySummaryService summaries;
    @Autowired
    private TransactionService transactions;
    @Autowired
    private PrivacyService privacy;
    @Autowired
    private MeterRegistry meters;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @MockitoSpyBean
    private AnalyticsService analytics;

    // ---- helpers -----------------------------------------------------------------------------------------------

    private String userId(TestUser user) {
        return jdbc.queryForObject("select id from users where email = ?", String.class, user.email());
    }

    private String add(TestUser user, String date, String type, String category, String amount) throws Exception {
        String categoryJson = category == null ? "" : ",\"category\":\"" + category + "\"";
        String body = mvc.perform(as(user, post("/api/transactions").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"t-" + UUID.randomUUID() + "\",\"amount\":" + amount + ",\"type\":\"" + type
                                + "\",\"date\":\"" + date + "\"" + categoryJson + "}")))
                .andReturn().getResponse().getContentAsString();
        return json.readTree(body).get("id").asText();
    }

    private List<Map<String, Object>> rows(String userId) {
        return jdbc.queryForList(FIGURES, userId);
    }

    /** The table must say exactly what GET /api/analytics/monthly says. */
    private void assertTableMatchesApi(TestUser user) {
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            JsonNode api = json.readTree(mvc.perform(as(user, get("/api/analytics/monthly")))
                    .andReturn().getResponse().getContentAsString());
            List<Map<String, Object>> table = rows(userId(user));
            assertThat(table).hasSize(api.size());
            for (int i = 0; i < api.size(); i++) {
                JsonNode expected = api.get(i);
                Map<String, Object> actual = table.get(i);
                assertThat(actual.get("month").toString().trim()).isEqualTo(expected.get("month").asText());
                for (var column : Map.of("income", "income", "gross_expenses", "grossExpenses", "refunds", "refunds",
                        "expenses", "expenses", "net_cash_flow", "netCashFlow").entrySet()) {
                    assertThat((BigDecimal) actual.get(column.getKey())).as(column.getKey())
                            .isEqualByComparingTo(new BigDecimal(expected.get(column.getValue()).asText()));
                }
                assertThat(((Number) actual.get("transaction_count")).intValue()).isEqualTo(expected.get("transactionCount").asInt());
            }
        });
    }

    private List<UUID> eventIds(String userId) {
        return jdbc.queryForList("select id from event_outbox where tenant = ? order by occurred_at, id", UUID.class, "user:" + userId);
    }

    // ---- behaviour ---------------------------------------------------------------------------------------------

    @Test
    void theSummaryFollowsCreatesMovesAndDeletes() throws Exception {
        TestUser user = registerUser();
        add(user, "2026-03-01", "INCOME", "INCOME", "50000.00");
        String rent = add(user, "2026-03-03", "EXPENSE", "HOUSING", "20000.50");
        add(user, "2026-04-05", "EXPENSE", "GROCERIES", "1000.25");
        assertTableMatchesApi(user);

        mvc.perform(as(user, put("/api/transactions/" + rent).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"rent\",\"amount\":21000.00,\"type\":\"EXPENSE\",\"date\":\"2026-05-03\"}")));
        assertTableMatchesApi(user);

        mvc.perform(as(user, delete("/api/transactions/" + rent)));
        assertTableMatchesApi(user);
        assertThat(rows(userId(user))).extracting(r -> r.get("month").toString().trim()).containsExactly("2026-03", "2026-04");
    }

    @Test
    void automaticCategoriesRefreshTheSummary() throws Exception {
        TestUser user = registerUser();
        String id = add(user, "2026-03-04", "EXPENSE", null, "5000.00");
        assertTableMatchesApi(user);

        transactions.applyAutomaticCategories(userId(user), Map.of(id, new AutomaticCategory(
                TransactionCategory.TRANSFERS, CategorySource.RULE, new BigDecimal("0.90"), false,
                "rules-test", "transfers.test", false)));

        assertTableMatchesApi(user);
        assertThat((BigDecimal) rows(userId(user)).getFirst().get("expenses")).isEqualByComparingTo("0");
    }

    @Test
    void deliveringTheSameEventsAgainChangesNothing() throws Exception {
        TestUser user = registerUser();
        add(user, "2026-03-01", "INCOME", "INCOME", "100.00");
        add(user, "2026-03-02", "EXPENSE", "DINING", "40.00");
        assertTableMatchesApi(user);
        String id = userId(user);
        var before = rows(id);

        eventIds(id).forEach(event -> {
            outbox.deliverEventById(event);
            outbox.deliverEventById(event);
        });

        assertThat(rows(id)).isEqualTo(before);
        assertThat(jdbc.queryForObject("select count(*) from processed_event p join event_outbox o on o.id = p.event_id "
                + "where p.consumer = ? and o.tenant = ?", Integer.class, AnalyticsRefreshConsumer.CONSUMER_NAME, "user:" + id))
                .isEqualTo(eventIds(id).stream().filter(e -> "com.finguard.ledger.period_changed".equals(
                        jdbc.queryForObject("select event_type from event_outbox where id = ?", String.class, e))).toList().size());
    }

    @Test
    void replayingTheEventsProducesIdenticalFigures() throws Exception {
        TestUser user = registerUser();
        add(user, "2026-02-10", "EXPENSE", "UTILITIES", "999.99");
        add(user, "2026-03-01", "INCOME", "INCOME", "1000.00");
        add(user, "2026-03-09", "INCOME", "REFUNDS", "10.10");
        assertTableMatchesApi(user);
        String id = userId(user);
        var before = rows(id);

        // The replay procedure of docs/runbooks/event-replay.md, limited to this user.
        jdbc.update("delete from analytics.monthly_summary where user_id = ?", id);
        jdbc.update("delete from processed_event where consumer = ? and event_id in (select id from event_outbox where tenant = ?)",
                AnalyticsRefreshConsumer.CONSUMER_NAME, "user:" + id);
        jdbc.update("update event_outbox set published_at = null, attempts = 0 where tenant = ?", "user:" + id);

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            outbox.relayPendingEvents();
            assertThat(rows(id)).isEqualTo(before);
        });
    }

    @Test
    void theSummaryCanBeRebuiltFromTheLedgerAlone() throws Exception {
        TestUser user = registerUser();
        add(user, "2026-01-15", "EXPENSE", "DINING", "250.00");
        add(user, "2026-02-15", "INCOME", "INCOME", "500.00");
        assertTableMatchesApi(user);
        String id = userId(user);
        var before = rows(id);
        jdbc.update("delete from analytics.monthly_summary where user_id = ?", id);
        jdbc.update("insert into analytics.monthly_summary (user_id, month, income, gross_expenses, refunds, expenses, "
                + "net_cash_flow, transaction_count) values (?, '2019-01', 1, 1, 0, 1, 0, 1)", id); // stale month

        summaries.rebuildAll();

        assertThat(rows(id)).isEqualTo(before);
    }

    /** Inserts a ledger row directly, so that no event and therefore no automatic refresh follows. */
    private void insertWithoutEvent(String userId, String date, String amount) {
        jdbc.update("insert into transactions (id, user_id, title, amount, type, source, txn_date, created_at) "
                + "values (?, ?, 'direct', ?::numeric, 'EXPENSE', 'MANUAL', ?::date, now())",
                UUID.randomUUID().toString(), userId, amount, date);
    }

    private BigDecimal storedExpenses(String userId) {
        return (BigDecimal) rows(userId).getFirst().get("expenses");
    }

    @Test
    void aSlowRefreshCannotOverwriteALaterOneWithStaleFigures() throws Exception {
        TestUser user = registerUser();
        add(user, "2026-03-01", "EXPENSE", "DINING", "100.00");
        assertTableMatchesApi(user);
        String id = userId(user);
        CountDownLatch firstHasRead = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        // Pause the first refresh between reading the ledger and writing the summary.
        doAnswer(call -> {
            Object result = call.callRealMethod();
            if (first.compareAndSet(true, false)) {
                firstHasRead.countDown();
                release.await(20, TimeUnit.SECONDS);
            }
            return result;
        }).when(analytics).monthlyFlowsOf(anyList());
        YearMonth march = YearMonth.of(2026, 3);

        CompletableFuture<Void> slow = CompletableFuture.runAsync(() -> summaries.refresh(id, march));
        assertThat(firstHasRead.await(10, TimeUnit.SECONDS)).isTrue();
        insertWithoutEvent(id, "2026-03-02", "50.00");
        CompletableFuture<Void> later = CompletableFuture.runAsync(() -> summaries.refresh(id, march));
        Thread.sleep(1000); // without serialisation the later refresh finishes here, ahead of the slow one
        release.countDown();
        slow.get(10, TimeUnit.SECONDS);
        later.get(10, TimeUnit.SECONDS);

        assertThat(storedExpenses(id)).isEqualByComparingTo("150.00");
    }

    @Test
    void aRestrictedDatabaseRoleWithoutASignedInUserStillSeesTheLedger() throws Exception {
        TestUser user = registerUser();
        add(user, "2026-03-01", "EXPENSE", "DINING", "100.00");
        assertTableMatchesApi(user);
        String id = userId(user);
        insertWithoutEvent(id, "2026-03-02", "25.00");

        // What the relay thread looks like once the application role is subject to row-level security.
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.execute("set local role finguard_app");
            summaries.refresh(id, YearMonth.of(2026, 3));
        });

        assertThat(storedExpenses(id)).isEqualByComparingTo("125.00");
    }

    @Test
    void deletingTheAccountRemovesItsSummaries() throws Exception {
        TestUser user = registerUser();
        add(user, "2026-03-01", "INCOME", "INCOME", "100.00");
        assertTableMatchesApi(user);
        String id = userId(user);

        privacy.executeHardDelete(id, "TEST");
        outbox.relayPendingEvents(); // late events of a deleted account must not bring rows back

        assertThat(rows(id)).isEmpty();
    }

    @Test
    void aRefreshThatOverlapsAccountDeletionLeavesNoSummaryBehind() throws Exception {
        TestUser user = registerUser();
        add(user, "2026-03-01", "INCOME", "INCOME", "100.00");
        assertTableMatchesApi(user);
        String id = userId(user);
        CountDownLatch hasRead = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            Object result = call.callRealMethod();
            hasRead.countDown();
            release.await(20, TimeUnit.SECONDS);
            return result;
        }).when(analytics).monthlyFlowsOf(anyList());

        // The refresh has read the ledger; the account is deleted before it writes.
        CompletableFuture<Void> late = CompletableFuture.runAsync(() -> summaries.refresh(id, YearMonth.of(2026, 3)));
        assertThat(hasRead.await(10, TimeUnit.SECONDS)).isTrue();
        privacy.executeHardDelete(id, "TEST");
        release.countDown();
        late.handle((done, refused) -> done).get(10, TimeUnit.SECONDS); // writing may be refused; it must not stick

        assertThat(rows(id)).isEmpty();
    }

    @Test
    void eachCategoryReviewIsCountedOnceByRuleAndDecision() throws Exception {
        TestUser user = registerUser();
        String id = add(user, "2026-03-04", "EXPENSE", null, "300.00");
        transactions.applyAutomaticCategories(userId(user), Map.of(id, new AutomaticCategory(
                TransactionCategory.DINING, CategorySource.RULE, new BigDecimal("0.75"), false,
                "rules-test", "dining.zomato", true)));
        double before = reviews("CHANGED", "RULE", "dining");

        mvc.perform(as(user, patch("/api/transactions/" + id + "/category").contentType(MediaType.APPLICATION_JSON)
                .content("{\"category\":\"GROCERIES\"}")));
        await().atMost(Duration.ofSeconds(10)).until(() -> reviews("CHANGED", "RULE", "dining") == before + 1);
        eventIds(userId(user)).forEach(outbox::deliverEventById);

        assertThat(reviews("CHANGED", "RULE", "dining")).isEqualTo(before + 1);
    }

    private double reviews(String decision, String source, String rule) {
        var counter = meters.find("finguard.category.review.count")
                .tags("decision", decision, "source", source, "rule_family", rule).counter();
        return counter == null ? 0 : counter.count();
    }
}
