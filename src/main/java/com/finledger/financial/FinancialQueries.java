package com.finledger.financial;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class FinancialQueries {
    public record Account(UUID id, String number, String type, String status, Money balance) {}
    public record Transaction(UUID id, String reference, String type, String status, Money amount,
                              OffsetDateTime createdAt, OffsetDateTime postedAt) {}
    public record Run(UUID id, String status, int checked, int discrepancies,
                      OffsetDateTime startedAt, OffsetDateTime completedAt) {}

    private final JdbcTemplate jdbc;
    private final FinancialWork work;
    private final FinancialAccess access;

    FinancialQueries(JdbcTemplate jdbc, FinancialWork work, FinancialAccess access) {
        this.jdbc = jdbc;
        this.work = work;
        this.access = access;
    }

    public Account account(UUID id) {
        return work.run((actor, trace) -> first(jdbc.query("""
                select id, account_number, account_type, status, balance, currency_code from ledger.accounts
                where id=? and (? <> 'CUSTOMER' or user_id=?)
                """, (rs, row) -> new Account(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                rs.getString(4), new Money(rs.getBigDecimal(5), Money.Currency.valueOf(rs.getString(6)))),
                id, access.role(actor), actor)));
    }

    public Transaction transaction(UUID id) {
        return work.run((actor, trace) -> first(jdbc.query("""
                select t.id,t.reference_code,t.transaction_type,t.status,t.amount,t.currency_code,t.created_at,t.posted_at
                from ledger.financial_transactions t
                where t.id=? and (? <> 'CUSTOMER' or t.initiated_by_user_id=? or
                    (t.status in ('POSTED','REVERSED') and exists (
                        select from ledger.ledger_entries e join ledger.accounts a on a.id=e.account_id
                        where e.transaction_id=t.id and a.user_id=?)))
                """, (rs, row) -> new Transaction(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                rs.getString(4), new Money(rs.getBigDecimal(5), Money.Currency.valueOf(rs.getString(6))),
                rs.getObject(7, OffsetDateTime.class), rs.getObject(8, OffsetDateTime.class)),
                id, access.role(actor), actor, actor)));
    }

    public List<Run> runs(int limit, int offset) {
        if (limit < 1 || limit > 100 || offset < 0) throw new IllegalArgumentException("Invalid page");
        return work.run((actor, trace) -> {
            requireOversight(actor);
            return jdbc.query("""
                    select id,status,accounts_checked,discrepancies_found,started_at,completed_at
                    from ledger.reconciliation_runs order by started_at desc,id desc limit ? offset ?
                    """, (rs, row) -> new Run(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3),
                    rs.getInt(4), rs.getObject(5, OffsetDateTime.class), rs.getObject(6, OffsetDateTime.class)),
                    limit, offset);
        });
    }

    public Run run(UUID id) {
        return work.run((actor, trace) -> {
            requireOversight(actor);
            return first(jdbc.query("""
                    select id,status,accounts_checked,discrepancies_found,started_at,completed_at
                    from ledger.reconciliation_runs where id=?
                    """, (rs, row) -> new Run(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3),
                    rs.getInt(4), rs.getObject(5, OffsetDateTime.class), rs.getObject(6, OffsetDateTime.class)), id));
        });
    }

    private void requireOversight(UUID actor) {
        if (access.role(actor).equals("CUSTOMER")) throw FinancialAccess.denied();
    }

    private static <T> T first(List<T> results) {
        return results.stream().findFirst().orElseThrow(FinancialResourceException::new);
    }
}
