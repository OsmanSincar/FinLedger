package com.finledger.financial;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FinancialCoreTests extends FinancialFixture {
    @Test
    void ftc016CompetingDebits() throws Exception {
        fund(a,"100");
        var outcomes = race(5, i -> transfer(u1,"compete"+i,a,b,"40"));
        assertThat(outcomes).extracting(PostingService.Result::status).containsExactlyInAnyOrder(201,201,422,422,422);
        assertThat(outcomes.stream().filter(o -> "INSUFFICIENT_FUNDS".equals(o.error())).count()).isEqualTo(3);
        balance(a,"20");
        balance(b,"80");
        assertThat(count("select count(*) from financial_transactions where status='FAILED'")).isEqualTo(3);
        assertThat(count("select count(*) from ledger_entries")).isEqualTo(6);
        assertThat(reconciliation.run().status()).isEqualTo("MATCHED");
    }

    @Test
    void ftc017OppositeDirections() throws Exception {
        fund(a,"1000");
        fund(b,"1000");
        var outcomes = race(20, i -> i%2==0 ? transfer(u1,"op"+i,a,b,"10") : transfer(u2,"op"+i,b,a,"10"));
        assertThat(outcomes).allMatch(r -> r.status()==201);
        assertThat(metrics.find("financial.retry").counters()).isEmpty();
        balance(a,"1000");
        balance(b,"1000");
        assertThat(count("select count(*) from financial_transactions where transaction_type='TRANSFER'")).isEqualTo(20);
        assertThat(reconciliation.run().status()).isEqualTo("MATCHED");
    }

    @Test
    void ftc019ConcurrentReplay() throws Exception {
        fund(a,"500");
        var results = race(3, i -> transfer(u1,"dup",a,b,List.of("100","100.0","100.00").get(i)));
        assertThat(results).containsOnly(results.getFirst());
        assertThat(results.getFirst().status()).isEqualTo(201);
        assertThat(count("select count(*) from idempotency_keys where idempotency_key='dup' and request_hash=?",
                PostingService.digest("TRANSFER|"+a+"|"+b+"|USD|100.00|"))).isOne();
        balance(a,"400");
        balance(b,"100");
    }

    @Test
    void ftc020Conflict() {
        fund(a,"500");
        var first = transfer(u1,"same",a,b,"50");
        var conflict = transfer(u1,"same",a,b,"75");
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.error()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(transfer(u1,"same",a,b,"50.00")).isEqualTo(first);
        balance(a,"450");
        balance(b,"50");
        assertThat(count("select count(*) from audit_logs where event_type='IDEMPOTENCY_CONFLICT' and outcome='DENIED'")).isOne();
    }

    @Test
    void ftc022InternalAuthorizationBeforeReplay() {
        fund(a,"100");
        assertThat(transfer(u1,"auth",a,b,"50").status()).isEqualTo(201);
        owner.update("update users set status='SUSPENDED' where id=?",u1);
        for (var actor : List.of(u1,u2)) {
            var denied = transfer(actor,"auth",a,b,"50");
            assertThat(denied.status()).isEqualTo(403);
            assertThat(denied.transactionId()).isNull();
        }
        assertThat(count("select count(*) from audit_logs where outcome='DENIED'")).isEqualTo(2);
        assertThat(count("select count(*) from idempotency_keys where idempotency_key='auth'")).isOne();
        balance(a,"50");
        balance(b,"50");
    }

    @Test
    void ftc023ConcurrentReversals() throws Exception {
        fund(a,"100");
        var tx = transfer(u1,"first",a,b,"60").transactionId();
        var outcomes = race(2, i -> {
            identity.set(admin);
            return post.reverse("r"+i,tx,null);
        });
        assertThat(outcomes).extracting(PostingService.Result::status).containsExactlyInAnyOrder(201,409);
        balance(a,"100");
        balance(b,"0");
        assertThat(count("select count(*) from financial_transactions where id=? and status='REVERSED'",tx)).isOne();
        assertThat(count("""
                select count(*) from financial_transactions t join ledger_entries e on e.transaction_id=t.id
                join ledger_entries orig on orig.transaction_id=t.reversal_of_transaction_id
                    and orig.account_id=e.account_id and orig.amount=e.amount and orig.direction<>e.direction
                where t.reversal_of_transaction_id=?
                """,tx)).isEqualTo(2);
        assertThat(count("select count(*) from audit_logs where event_type='REVERSAL_POSTED'")).isOne();
    }

    @Test
    void ftc024ReversalCannotOverdraw() {
        fund(a,"100");
        var tx = transfer(u1,"first",a,b,"60").transactionId();
        transfer(u2,"spent",b,c,"50");
        identity.set(admin);
        var failed = post.reverse("r",tx,null);
        assertThat(failed.status()).isEqualTo(422);
        assertThat(failed.error()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(post.reverse("r",tx,null)).isEqualTo(failed);
        assertThat(count("select count(*) from financial_transactions where id=? and status='POSTED'",tx)).isOne();
        assertThat(count("select count(*) from financial_transactions where reversal_of_transaction_id=? and status='FAILED'",tx)).isOne();
        balance(a,"40");
        balance(b,"10");
        balance(c,"50");
    }

    @Test
    void ftc025SaturatedPool() throws Exception {
        fund(a,"1000");
        fund(b,"1000");
        fund(c,"1000");
        for (int i=0;i<7;i++) fund(account(u2,"USD"),"1000");
        var results = race(20, i -> i<12 ? transfer(u1,"ok"+i,a,b,"10") : transfer(u1,"bad"+i,b,a,"10"));
        assertThat(results.stream().filter(r -> r.status()==201).count()).isEqualTo(12);
        assertThat(results.stream().filter(r -> r.status()==403).count()).isEqualTo(8);
        assertThat(count("select count(*) from audit_logs where event_type='TRANSFER_POSTED'")).isEqualTo(12);
        assertThat(count("select count(*) from audit_logs where outcome='DENIED'")).isEqualTo(8);
        balance(a,"880");
        balance(b,"1120");
        assertThat(reconciliation.run().status()).isEqualTo("MATCHED");
    }

    @Test
    void ftc026IndependentSnapshot() {
        fund(a,"100");
        assertThat(reconciliation.run().status()).isEqualTo("MATCHED");
        owner.update("update accounts set balance=125 where id=?",a);
        var report = reconciliation.run();
        assertThat(report.status()).isEqualTo("MISMATCH_DETECTED");
        assertThat(report.discrepancies()).isOne();
        assertThat(count("""
                select count(*) from reconciliation_runs where id=? and discrepancy_details @>
                  jsonb_build_array(jsonb_build_object('accountId',?::uuid,'materializedBalance',125,
                                                       'ledgerBalance',100,'delta',25))
                """,report.id(),a)).isOne();
        assertThat(count("select count(*) from audit_logs where entity_id=? and outcome='FAILURE'",report.id())).isOne();
        balance(a,"125");
    }
}
