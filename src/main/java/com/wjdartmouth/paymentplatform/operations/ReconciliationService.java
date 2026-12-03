package com.wjdartmouth.paymentplatform.operations;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.OffsetDateTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReconciliationService {
    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;

    public ReconciliationService(JdbcTemplate jdbc, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.meters = meters;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReconciliationResponse reconcile() {
        Integer accountCount = jdbc.queryForObject("SELECT COUNT(*) FROM accounts", Integer.class);
        Integer accountMismatches = jdbc.queryForObject(
                """
                SELECT COUNT(*)
                FROM accounts AS account
                LEFT JOIN (
                    SELECT account_id, SUM(amount_minor) AS posted_minor
                    FROM ledger_entries
                    GROUP BY account_id
                ) AS ledger ON ledger.account_id = account.id
                WHERE account.balance_minor <> account.opening_balance_minor
                    + COALESCE(ledger.posted_minor, 0)
                """,
                Integer.class);
        Integer transferCount = jdbc.queryForObject("SELECT COUNT(*) FROM transfers", Integer.class);
        Integer transferViolations = jdbc.queryForObject(
                """
                SELECT COUNT(*)
                FROM (
                    SELECT transfer.id
                    FROM transfers AS transfer
                    LEFT JOIN ledger_entries AS entry ON entry.transfer_id = transfer.id
                    GROUP BY transfer.id, transfer.amount_minor, transfer.currency
                    HAVING COUNT(entry.id) <> 2
                        OR COALESCE(SUM(entry.amount_minor), 0) <> 0
                        OR COUNT(*) FILTER (WHERE entry.entry_side = 'DEBIT'
                            AND entry.amount_minor = -transfer.amount_minor
                            AND entry.currency = transfer.currency) <> 1
                        OR COUNT(*) FILTER (WHERE entry.entry_side = 'CREDIT'
                            AND entry.amount_minor = transfer.amount_minor
                            AND entry.currency = transfer.currency) <> 1
                ) AS violations
                """,
                Integer.class);
        boolean balanced = accountMismatches == 0 && transferViolations == 0;
        meters.counter("payment.reconciliation.checks", "result", balanced ? "balanced" : "imbalanced")
                .increment();
        return new ReconciliationResponse(
                balanced,
                accountCount,
                accountMismatches,
                transferCount,
                transferViolations,
                jdbc.queryForObject("SELECT CURRENT_TIMESTAMP", OffsetDateTime.class));
    }
}
