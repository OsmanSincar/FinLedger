package com.finledger.financial;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class AccountService {
    public enum Type { CUSTOMER_CHECKING, CUSTOMER_SAVINGS }
    public enum State { ACTIVE, FROZEN, CLOSED }
    public record Entry(UUID transactionId, String reference, String type, String status, String direction,
                        Money amount, Money balanceAfter, OffsetDateTime postedAt) {}

    private final JdbcTemplate jdbc;
    private final FinancialAccess access;
    private final FinancialWork work;
    private final FinancialAudit audit;

    AccountService(JdbcTemplate jdbc, FinancialAccess access, FinancialWork work, FinancialAudit audit) {
        this.jdbc = jdbc;
        this.access = access;
        this.work = work;
        this.audit = audit;
    }

    public UUID create(Type type, Money.Currency currency) {
        return work.run((actor, trace) -> {
            access.require(actor, "CUSTOMER");
            String number = "FL" + UUID.randomUUID().toString().replace("-", "");
            UUID id = jdbc.queryForObject("""
                    insert into ledger.accounts(account_number,user_id,account_category,account_type,normal_balance,currency_code)
                    values (?,?,'LIABILITY',?,'CREDIT',?) returning id
                    """, UUID.class, number, actor, type.name(), currency.name());
            audit.record(actor, "ACCOUNT_CREATED", "ACCOUNT", id, "CREATE", "SUCCESS", trace);
            return id;
        });
    }

    public void changeState(UUID account, State target) {
        work.run((actor, trace) -> {
            access.require(actor, "ADMIN");
            int rows = jdbc.update("""
                    update ledger.accounts set status=?,version=version+1,updated_at=clock_timestamp()
                    where id=? and user_id is not null and status <> 'CLOSED' and status <> ?
                      and (? <> 'CLOSED' or balance=0)
                    """, target.name(), account, target.name(), target.name());
            if (rows != 1) {
                requireExisting(account);
                throw new AccountStateConflict();
            }
            audit.record(actor, "ACCOUNT_" + target, "ACCOUNT", account, target.name(), "SUCCESS", trace);
            return null;
        });
    }

    private void authorizeRead(UUID actor, UUID account) {
        if (access.role(actor).equals("CUSTOMER")) access.requireOwner(actor, account);
        requireExisting(account);
    }

    private void requireExisting(UUID account) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists(select from ledger.accounts where id=?)", Boolean.class, account))) {
            throw new FinancialResourceException();
        }
    }

    public Money balance(UUID account) {
        return work.run((actor, trace) -> {
            authorizeRead(actor, account);
            return jdbc.queryForObject("select balance,currency_code from ledger.accounts where id=?",
                    (rs, row) -> new Money(rs.getBigDecimal(1), Money.Currency.valueOf(rs.getString(2))), account);
        });
    }

    public List<Entry> history(UUID account, int limit, int offset) {
        if (limit < 1 || limit > 200 || offset < 0) throw new IllegalArgumentException("Invalid page");
        return work.run((actor, trace) -> {
            authorizeRead(actor, account);
            return jdbc.query("""
                    select t.id,t.reference_code,t.transaction_type,t.status,e.direction,e.amount,
                           e.balance_after,e.currency_code,t.posted_at
                    from ledger.ledger_entries e join ledger.financial_transactions t on e.transaction_id=t.id
                    where e.account_id=? order by t.posted_at desc,t.id desc limit ? offset ?
                    """, (rs, row) -> {
                var currency = Money.Currency.valueOf(rs.getString(8));
                return new Entry(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), new Money(rs.getBigDecimal(6), currency),
                        new Money(rs.getBigDecimal(7), currency), rs.getObject(9, OffsetDateTime.class));
            }, account, limit, offset);
        });
    }
}
