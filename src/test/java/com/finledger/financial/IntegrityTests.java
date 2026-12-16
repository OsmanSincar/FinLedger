package com.finledger.financial;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

class IntegrityTests extends FinancialFixture {
    private String header(UUID id, String operation, UUID debit, UUID credit, String amount) {
        return """
                insert into financial_transactions(id,reference_code,transaction_type,currency_code,amount,
                    source_account_id,destination_account_id,initiated_by_user_id)
                values ('%s','%s','%s','USD',%s,'%s','%s','%s')
                """.formatted(id,id,operation,amount,debit,credit,u1);
    }

    private void invalidCommit(String operation, UUID destination, UUID entryDestination, int posted,
                               String finalState) throws Exception {
        var id = UUID.randomUUID();
        String before = snapshot();
        try (var db = DriverManager.getConnection(url,"ledger_migrator",OWNER); var stmt = db.createStatement()) {
            db.setAutoCommit(false);
            stmt.execute(header(id,operation,a,destination,"100"));
            if (posted > 0) {
                stmt.execute("""
                        insert into ledger_entries(transaction_id,account_id,direction,amount,currency_code,balance_after,entry_sequence)
                        values ('%s','%s','DEBIT',%d,'USD',0,1),('%s','%s','CREDIT',%d,'USD',0,2)
                        """.formatted(id,a,posted,id,entryDestination,posted));
            }
            if (!finalState.equals("PENDING")) {
                String change = finalState.equals("FAILED") ? "status='FAILED',failure_reason='TEST'"
                        : "status='POSTED',posted_at=now()";
                stmt.execute("update financial_transactions set " + change + " where id='" + id + "'");
            }
            assertThat(assertThrows(SQLException.class,db::commit).getSQLState()).isEqualTo("P0001");
        }
        assertThat(count("select count(*) from financial_transactions where id=?",id)).isZero();
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void ftc009BalancedWrongAmount() throws Exception {
        fund(a,"200");
        fund(b,"50");
        invalidCommit("TRANSFER",b,b,75,"POSTED");
    }

    @Test
    void ftc010WrongIdentityAndCategory() throws Exception {
        invalidCommit("TRANSFER",b,c,100,"POSTED");
        invalidCommit("OPENING_FUNDING",reserve,reserve,100,"POSTED");
    }

    @Test
    void ftc011NoLateInsertion() throws Exception {
        fund(a,"100");
        var posted = transfer(u1,"p",a,b,"10").transactionId();
        var reversed = transfer(u1,"r",a,b,"20").transactionId();
        var failed = transfer(u1,"f",a,b,"100").transactionId();
        identity.set(admin);
        assertThat(post.reverse("rev",reversed,null).status()).isEqualTo(201);
        var before = snapshot();
        try (var db = DriverManager.getConnection(url,"ledger_migrator",OWNER)) {
            for (UUID id : List.of(posted,reversed,failed)) {
                reject(db,"23001","""
                        insert into ledger_entries(transaction_id,account_id,direction,amount,currency_code,balance_after,entry_sequence)
                        values ('%s','%s','DEBIT',1,'USD',99,3)
                        """.formatted(id,a));
            }
            reject(db,"23001","update financial_transactions set amount=2");
            reject(db,"23001","update financial_transactions set status='PENDING',posted_at=null");
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void ftc012IncompleteStates() throws Exception {
        invalidCommit("TRANSFER",b,b,0,"PENDING");
        invalidCommit("TRANSFER",b,b,100,"FAILED");
        invalidCommit("TRANSFER",b,b,0,"POSTED");
        var before = snapshot();
        try (var db = DriverManager.getConnection(url,"ledger_migrator",OWNER); var stmt = db.createStatement()) {
            db.setAutoCommit(false);
            stmt.execute("""
                    insert into idempotency_keys(scope_user_id,operation_type,idempotency_key,request_hash)
                    values ('%s','TRANSFER','unfinished',repeat('a',64))
                    """.formatted(u1));
            assertThat(assertThrows(SQLException.class,db::commit).getSQLState()).isEqualTo("P0001");
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    private void invalidCall(UUID from, UUID to, String type, String amount, String state) throws Exception {
        String hash = PostingService.digest(type+"|"+from+"|"+to+"|USD|10.00|");
        try (var db = pool.getConnection()) {
            reject(db,state,"""
                    select ledger.post_financial_transaction('%s','bad','%s','invalid','%s','%s','%s','USD',
                        %s::numeric,null,null,null)
                    """.formatted(u1,hash,type,from,to,amount));
        }
    }

    @Test
    void ftc008RejectInvalidDirectCalls() throws Exception {
        fund(a,"100");
        fund(b,"100");
        UUID euro = account(u2,"EUR");
        var before = snapshot();
        invalidCall(b,a,"TRANSFER","10","42501");
        invalidCall(a,a,"TRANSFER","10","22023");
        invalidCall(a,euro,"TRANSFER","10","22023");
        invalidCall(reserve,a,"TRANSFER","10","42501");
        invalidCall(a,reserve,"TRANSFER","10","22023");
        invalidCall(a,b,"UNKNOWN","10","22023");
        invalidCall(a,b,"SIMULATED_DEPOSIT","10","42501");
        for (var amount : List.of("0","-50","NULL")) invalidCall(a,b,"TRANSFER",amount,"22023");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void ftc014RejectInexactAndNonfinite() throws Exception {
        fund(a,"100");
        var before = snapshot();
        for (String bad : List.of("10.125","0.001","10.1299","0.00","-5","NaN","Infinity","-Infinity")) {
            assertThatThrownBy(() -> usd(bad).positive()).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> Money.parse("10","GBP")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> usd("10").plus(Money.parse("10","EUR"))).isInstanceOf(IllegalArgumentException.class);
        assertThat(usd("1.000").plus(usd("0.01")).minus(usd("0.01"))).isEqualTo(usd("1"));
        for (String bad : List.of("10.126","'NaN'","'Infinity'","'-Infinity'")) invalidCall(a,b,"TRANSFER",bad,"22023");
        try (var db = DriverManager.getConnection(url,"ledger_migrator",OWNER)) {
            reject(db,"23514",header(UUID.randomUUID(),"TRANSFER",a,b,"'NaN'"));
            reject(db,"23514","update accounts set balance='NaN' where id='"+a+"'");
            reject(db,"23514","update accounts set balance=-1 where id='"+a+"'");
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void ftc015Overflow() throws Exception {
        String max = "999999999999999.99";
        fund(a,max);
        assertThatThrownBy(() -> usd(max).plus(usd("0.01"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> usd("1000000000000000")).isInstanceOf(IllegalArgumentException.class);
        invalidCall(a,b,"TRANSFER","1000000000000000","23514");
        assertThat(post.deposit("overflow",a,usd("0.01"),null).status()).isEqualTo(422);
        balance(a,max);
        balance(b,"0");
        balance(reserve,max);
        assertThat(count("select count(*) from financial_transactions")).isOne();
        assertThat(count("select count(*) from idempotency_keys")).isOne();
    }
}
