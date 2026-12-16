package com.finledger.financial;

import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecoveryTests extends FinancialFixture {

    @Test
    void retryBudgetStopsAtThreeAttempts() {
        fund(a,"100");
        owner.execute("create sequence ledger.retry_count");
        owner.execute("""
                create function ledger.block_posting() returns trigger language plpgsql as $$
                begin
                    perform nextval('ledger.retry_count');
                    raise exception 'Unavailable' using errcode = '55P03';
                end $$
                """);
        owner.execute("""
                create trigger block before insert on ledger.ledger_entries
                for each row execute function ledger.block_posting()
                """);
        assertThat(transfer(u1,"blocked",a,b,"10").status()).isEqualTo(503);
        assertThat(owner.queryForObject("select last_value from retry_count",Long.class)).isEqualTo(3);
        assertThat(count("select count(*) from idempotency_keys where idempotency_key='blocked'")).isZero();
        assertThat(count("select count(*) from audit_logs where event_type='REQUEST_FAILURE'")).isOne();
        balance(a,"100");
        balance(b,"0");
    }

    @Test
    void missingIdentityFailsClosed() {
        fund(a,"50");
        identity.remove();
        var before = snapshot();
        assertThat(post.transfer("anonymous",a,b,usd("10"),null).status()).isEqualTo(403);
        assertThatThrownBy(() -> accounts.history(a,10,0)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(reconciliation::run).isInstanceOf(AccessDeniedException.class);
        assertThat(snapshot()).isEqualTo(before);
        identity.set(u1);
        assertThatThrownBy(() -> accounts.changeState(b, AccountService.State.FROZEN))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(count("select count(*) from accounts where status='FROZEN'")).isZero();
    }

    @Test
    void supportedCurrenciesAndScopeIsolation() {
        for (String currency : List.of("TRY","USD","EUR")) {
            var source = account(u1,currency);
            var destination = account(u2,currency);
            identity.set(admin);
            var amount = Money.parse("1.20",currency);
            assertThat(post.opening(currency,source,amount,null).status()).isEqualTo(201);
            identity.set(u1);
            assertThat(post.transfer(currency,source,destination,amount,null).status()).isEqualTo(201);
            identity.set(u2);
            assertThat(post.transfer(currency,destination,source,amount,null).status()).isEqualTo(201);
            assertThat(count("select count(*) from idempotency_keys where idempotency_key=?",currency)).isEqualTo(3);
            balance(source,"1.20");
            balance(destination,"0");
        }
        identity.set(admin);
        assertThat(reconciliation.run().status()).isEqualTo("MATCHED");
    }

    @Test
    void ftc013FaultAfterPostingBeforeCommit() {
        fund(a,"100");
        fund(b,"20");
        var failing = new org.springframework.jdbc.core.JdbcTemplate(pool) {
            @Override
            public <T> T queryForObject(String query, Class<T> type, Object... args) {
                T value = super.queryForObject(query,type,args);
                if (query.contains("post_financial_transaction")) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void beforeCommit(boolean readOnly) {
                            throw new IllegalStateException("before commit fault");
                        }
                    });
                }
                return value;
            }
        };
        var access = new FinancialAccess(sql,java.util.Optional.of(identity::get));
        var work = new FinancialWork(sql,access,new FinancialAudit(sql,metrics),metrics);
        var service = new PostingService(work,access,failing,json);
        identity.set(u1);
        assertThatThrownBy(() -> service.transfer("partial",a,b,usd("30"),null))
                .isInstanceOf(IllegalStateException.class).hasMessage("before commit fault");
        balance(a,"100");
        balance(b,"20");
        assertThat(count("select count(*) from financial_transactions where transaction_type='TRANSFER'")).isZero();
        assertThat(count("select count(*) from idempotency_keys where idempotency_key='partial'")).isZero();
        assertThat(count("select count(*) from audit_logs where outcome='FAILURE'")).isOne();
        assertThat(transfer(u1,"partial",a,b,"30").status()).isEqualTo(201);
        balance(a,"70");
        balance(b,"50");
    }

    // Sequence increments survive rollback, allowing a deterministic exception only on attempt one.
    private void inject(String state, String triggerTable, String condition) {
        owner.execute("create sequence ledger.attempts");
        owner.execute("create sequence ledger.first_xid");
        owner.execute("""
                create function ledger.interrupt_attempt() returns trigger language plpgsql as $$
                begin
                    if nextval('ledger.attempts') = 1 then
                        perform setval('ledger.first_xid',txid_current());
                        raise exception 'Injected fault' using errcode = '%s';
                    end if;
                    if txid_current() = (select last_value from ledger.first_xid) then
                        raise exception 'Reused aborted transaction';
                    end if;
                    return new;
                end $$
                """.formatted(state));
        owner.execute("create trigger fault before insert on ledger."+triggerTable+
                " for each row when ("+condition+") execute function ledger.interrupt_attempt()");
    }

    @Test
    void ftc018InjectedDeadlock() {
        fund(a,"100");
        inject("40P01","ledger_entries","new.entry_sequence=2");
        assertThat(transfer(u1,"retry",a,b,"25").status()).isEqualTo(201);
        assertThat(metrics.get("financial.retry").tag("state","40P01").counter().count()).isEqualTo(1);
        assertThat(owner.queryForObject("select last_value from attempts",Long.class)).isEqualTo(2);
        balance(a,"75");
        balance(b,"25");
    }

    @Test
    void ftc018ActualLockTimeout() throws Exception {
        fund(a,"100");
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var blocker = threads.submit(() -> {
                try (var db = DriverManager.getConnection(url,"ledger_migrator",OWNER);
                     var stmt = db.prepareStatement("select id from accounts where id=? for update")) {
                    db.setAutoCommit(false);
                    stmt.setObject(1,a);
                    stmt.execute();
                    locked.countDown();
                    assertThat(release.await(10,TimeUnit.SECONDS)).isTrue();
                    db.rollback();
                }
                return true;
            });
            assertThat(locked.await(5,TimeUnit.SECONDS)).isTrue();
            var counter = metrics.counter("financial.retry","state","55P03");
            var worker = threads.submit(() -> transfer(u1,"lock",a,b,"25"));
            try {
                long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
                while (counter.count()==0 && System.nanoTime()<deadline && !worker.isDone()) {
                    java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(2));
                }
                assertThat(counter.count()).isEqualTo(1);
            } finally {
                release.countDown();
            }
            assertThat(blocker.get()).isTrue();
            assertThat(worker.get(8,TimeUnit.SECONDS).status()).isEqualTo(201);
            assertThat(counter.count()).isEqualTo(1);
        }
        balance(a,"75");
        balance(b,"25");
    }

    @Test
    void ftc021TransientFailureAfterFirstLeg() {
        fund(a,"100");
        inject("08006","ledger_entries","new.entry_sequence=2");
        assertThat(transfer(u1,"transient",a,b,"20").status()).isEqualTo(503);
        assertThat(count("select count(*) from idempotency_keys where idempotency_key='transient'")).isZero();
        assertThat(count("select count(*) from ledger_entries")).isEqualTo(2);
        balance(a,"100");
        balance(b,"0");
        assertThat(transfer(u1,"transient",a,b,"20").status()).isEqualTo(201);
        balance(a,"80");
        balance(b,"20");
    }

    @Test
    void failedAtomicAuditRollsBackEverything() {
        fund(a,"100");
        inject("P0001","audit_logs","new.event_type='TRANSFER_POSTED'");
        assertThatThrownBy(() -> transfer(u1,"audit",a,b,"10")).isInstanceOf(org.springframework.dao.DataAccessException.class);
        balance(a,"100");
        balance(b,"0");
        assertThat(count("select count(*) from idempotency_keys where idempotency_key='audit'")).isZero();
        assertThat(count("select count(*) from ledger_entries")).isEqualTo(2);
        assertThat(count("select count(*) from audit_logs where event_type='TRANSFER_POSTED'")).isZero();
    }

    @Test
    void fundingLifecycleReplayAndHistory() {
        fund(a,"100");
        var deposit = post.deposit("cash",a,usd("20")," memo ");
        assertThat(deposit.status()).isEqualTo(201);
        assertThat(post.deposit("cash",a,usd("20"),"memo")).isEqualTo(deposit);
        var withdrawal = post.withdraw("cash",a,usd("30"),null);
        assertThat(withdrawal.status()).isEqualTo(201);
        balance(a,"90");
        balance(reserve,"90");
        assertThat(post.reverse("undo",withdrawal.transactionId(),null).status()).isEqualTo(201);
        assertThat(post.reverse("refund",deposit.transactionId(),null).status()).isEqualTo(201);
        balance(a,"100");
        balance(reserve,"100");
        accounts.changeState(a,AccountService.State.FROZEN);
        var frozen = transfer(u1,"freeze",a,b,"10");
        assertThat(frozen.error()).isEqualTo("ACCOUNT_FROZEN");
        identity.set(admin);
        accounts.changeState(a,AccountService.State.ACTIVE);
        accounts.changeState(b,AccountService.State.CLOSED);
        assertThat(transfer(u1,"freeze",a,b,"10")).isEqualTo(frozen);
        assertThat(transfer(u1,"closed",a,b,"10").error()).isEqualTo("ACCOUNT_CLOSED");
        assertThat(accounts.balance(a)).isEqualTo(usd("100"));
        assertThat(accounts.history(a,10,0)).hasSize(5);
        assertThatThrownBy(() -> accounts.balance(b)).isInstanceOf(AccessDeniedException.class);
        assertThat(post.deposit("denied",a,usd("1"),null).status()).isEqualTo(403);
        identity.set(user("AUDITOR"));
        assertThat(accounts.history(a,1,0)).hasSize(1);
        assertThat(post.reverse("denied",deposit.transactionId(),null).status()).isEqualTo(403);
        assertThat(reconciliation.run().status()).isEqualTo("MATCHED");
    }
}
