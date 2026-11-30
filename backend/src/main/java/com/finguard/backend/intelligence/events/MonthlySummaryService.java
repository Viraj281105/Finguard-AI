package com.finguard.backend.intelligence.events;

import com.finguard.backend.common.tenant.TenantContext;
import com.finguard.backend.intelligence.dto.MonthlyFlowDto;
import com.finguard.backend.intelligence.service.AnalyticsService;
import com.finguard.backend.ledger.transactions.Transaction;
import com.finguard.backend.ledger.transactions.TransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.YearMonth;
import java.util.List;

/**
 * Maintains {@code analytics.monthly_summary} (S2-05, ADR-020). A month is always <b>recomputed from the ledger</b> with
 * the same function the analytics API uses, never adjusted by a delta, so applying an event twice, out of order or after
 * a replay ends in the same figures.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MonthlySummaryService {

    private static final int BULK_TIMEOUT_SECONDS = 120;

    private final JdbcTemplate jdbc;
    private final TransactionRepository transactions;
    private final AnalyticsService analytics;
    private final PlatformTransactionManager transactionManager;

    @Transactional
    public void refresh(String userId, YearMonth month) {
        // The relay thread has no signed-in user: make exactly this user's rows visible to row-level security for the
        // rest of the transaction. Without this a restricted database role would see an empty ledger and leave the
        // summary stale.
        jdbc.queryForObject("select set_config('app.current_user_id', ?, true)", String.class, userId);
        // One refresh of a user's month at a time, held until commit. Otherwise a refresh that read the ledger earlier
        // could write after a later one and leave stale figures behind.
        jdbc.query("select pg_advisory_xact_lock(hashtextextended(?, 0))", (ResultSetExtractor<Void>) rs -> null,
                "monthly_summary:" + userId + ":" + month);

        List<Transaction> ledger = transactions.findByUserIdAndDateBetween(userId, month.atDay(1), month.atEndOfMonth());
        if (ledger.isEmpty()) {
            jdbc.update("delete from analytics.monthly_summary where user_id = ? and month = ?", userId, month.toString());
            return;
        }
        MonthlyFlowDto flow = analytics.monthlyFlowsOf(ledger).getFirst();
        jdbc.update("""
                insert into analytics.monthly_summary (user_id, month, income, gross_expenses, refunds, expenses,
                    net_cash_flow, savings_rate, transaction_count, refreshed_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, clock_timestamp())
                on conflict (user_id, month) do update set
                    income = excluded.income, gross_expenses = excluded.gross_expenses, refunds = excluded.refunds,
                    expenses = excluded.expenses, net_cash_flow = excluded.net_cash_flow,
                    savings_rate = excluded.savings_rate, transaction_count = excluded.transaction_count,
                    refreshed_at = excluded.refreshed_at
                """,
                userId, month.toString(), flow.income(), flow.grossExpenses(), flow.refunds(), flow.expenses(),
                flow.netCashFlow(), flow.savingsRate(), flow.transactionCount());
    }

    /**
     * Recomputes every user-month that has ledger rows or a summary row, one transaction each. This is the recovery path
     * when events are gone (purged after their retention period) or the table was dropped or is distrusted.
     */
    public void rebuildAll() {
        record Key(String userId, YearMonth month) {
        }
        var listing = new TransactionTemplate(transactionManager);
        listing.setTimeout(BULK_TIMEOUT_SECONDS); // reads the whole ledger: longer than the request budget
        List<Key> keys = TenantContext.callAsSystem(() -> listing.execute(status -> jdbc.query("""
                select user_id, to_char(txn_date, 'YYYY-MM') as month from transactions
                union
                select user_id, month from analytics.monthly_summary
                """, (rs, n) -> new Key(rs.getString(1), YearMonth.parse(rs.getString(2).trim())))));
        var each = new TransactionTemplate(transactionManager);
        for (Key key : keys) {
            each.executeWithoutResult(status -> refresh(key.userId(), key.month()));
        }
        log.info("Rebuilt analytics.monthly_summary: {} user-months recomputed", keys.size());
    }
}
