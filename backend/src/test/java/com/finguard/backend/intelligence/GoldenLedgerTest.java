package com.finguard.backend.intelligence;

import com.finguard.backend.intelligence.dto.MonthlyFlowDto;
import com.finguard.backend.intelligence.service.AnalyticsService;
import com.finguard.backend.ledger.transactions.Transaction;
import com.finguard.backend.ledger.transactions.TransactionCategory;
import com.finguard.backend.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S2-02: the figures the application computes are checked against {@code contracts/golden/ledger-golden.json}, worked out
 * by hand and shared with the Go reconciler's tests, and against the identities that must hold for any ledger.
 */
class GoldenLedgerTest extends IntegrationTest {

    private static final Path GOLDEN = Path.of("..", "contracts", "golden", "ledger-golden.json");
    private static final int CASES = 10_000;

    @Autowired
    private AnalyticsService analytics;

    @Test
    void theApplicationMatchesTheHandComputedMonths() throws Exception {
        JsonNode golden = new ObjectMapper().readTree(Files.readString(GOLDEN));
        int checked = 0;
        for (JsonNode user : golden.path("users")) {
            List<Transaction> rows = new ArrayList<>();
            for (JsonNode tx : user.path("transactions")) {
                rows.add(row(LocalDate.parse(tx.path("date").asString()), tx.path("type").asString(),
                        tx.path("amount").asString(), tx.path("category").asString(null), tx.path("needsReview").asBoolean()));
            }
            List<MonthlyFlowDto> actual = analytics.monthlyFlowsOf(rows);
            assertThat(actual).hasSize(user.path("months").size());
            for (int i = 0; i < actual.size(); i++) {
                MonthlyFlowDto got = actual.get(i);
                JsonNode want = user.path("months").get(i);
                assertThat(List.of(got.month(), got.income().toPlainString(), got.grossExpenses().toPlainString(),
                        got.refunds().toPlainString(), got.expenses().toPlainString(), got.netCashFlow().toPlainString(),
                        String.valueOf(got.savingsRate() == null ? null : got.savingsRate().toPlainString()),
                        String.valueOf(got.transactionCount())))
                        .as("%s %s", user.path("id").asString(), got.month())
                        .containsExactly(want.path("month").asString(), want.path("income").asString(),
                                want.path("grossExpenses").asString(), want.path("refunds").asString(),
                                want.path("expenses").asString(), want.path("netCashFlow").asString(),
                                String.valueOf(want.path("savingsRate").asString(null)),
                                want.path("transactionCount").asString());
                checked++;
            }
        }
        assertThat(checked).isGreaterThanOrEqualTo(11);
    }

    @Test
    void theIdentitiesHoldForAnyMonthWhateverTheRowOrder() {
        Random random = new Random(20261130L); // fixed seed: a failure can be repeated
        TransactionCategory[] categories = TransactionCategory.values();
        for (int c = 0; c < CASES; c++) {
            List<Transaction> rows = new ArrayList<>();
            int size = 1 + random.nextInt(25);
            for (int i = 0; i < size; i++) {
                int pick = random.nextInt(categories.length + 1);
                rows.add(row(LocalDate.of(2026, 3, 1 + random.nextInt(28)), random.nextBoolean() ? "INCOME" : "EXPENSE",
                        BigDecimal.valueOf(1 + random.nextLong(1_000_000_000_000_000L), 2).toPlainString(),
                        pick == categories.length ? null : categories[pick].name(), random.nextBoolean()));
            }
            MonthlyFlowDto month = analytics.monthlyFlowsOf(rows).getFirst();
            assertThat(month.netCashFlow()).as("case %d", c)
                    .isEqualByComparingTo(month.income().add(month.refunds()).subtract(month.grossExpenses()));
            assertThat(month.expenses()).as("case %d", c)
                    .isEqualByComparingTo(month.grossExpenses().subtract(month.refunds()).max(BigDecimal.ZERO));
            assertThat(List.of(month.income().scale(), month.grossExpenses().scale(), month.refunds().scale(),
                    month.expenses().scale(), month.netCashFlow().scale())).as("case %d", c).containsOnly(2);
            Collections.shuffle(rows, random);
            assertThat(analytics.monthlyFlowsOf(rows).getFirst()).as("case %d", c).isEqualTo(month);
        }
    }

    private static Transaction row(LocalDate date, String type, String amount, String category, boolean needsReview) {
        Transaction t = new Transaction();
        t.setDate(date);
        t.setType(Transaction.TransactionType.valueOf(type));
        t.setAmount(new BigDecimal(amount));
        t.setCategory(category);
        t.setCategoryNeedsReview(needsReview);
        return t;
    }
}
