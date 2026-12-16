package com.finledger.financial;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PrivilegeTests extends FinancialFixture {
    @Test
    void ftc001DefinerAndShadowing() throws Exception {
        assertThat(count("""
                select count(*) from pg_proc p join pg_namespace n on n.oid=p.pronamespace
                where n.nspname='ledger' and p.proname in ('post_financial_transaction','post_reversal_transaction')
                  and p.prosecdef and p.proowner='ledger_migrator'::regrole
                  and p.proconfig @> array['search_path=pg_catalog, ledger, pg_temp']
                  and not has_function_privilege('public',p.oid,'EXECUTE')
                  and has_function_privilege('ledger_runtime',p.oid,'EXECUTE')
                  and p.prosrc like '%ledger.apply_posting(%'
                """)).isEqualTo(2);
        fund(a,"100");
        try (var adminDb = DriverManager.getConnection(url,"finledger",ADMIN); var stmt = adminDb.createStatement();
             var runtime = pool.getConnection(); var command = runtime.createStatement()) {
            reject(runtime,"42501","create temp table accounts(id int)");
            // Only this isolated database relaxes TEMP for the shadowing experiment.
            stmt.execute("grant temp on database "+database+" to ledger_runtime");
            try {
                command.execute("create temp table accounts(id int)");
                command.execute("create function pg_temp.trunc(numeric,int) returns numeric language sql as 'select 0::numeric'");
                String hash = PostingService.digest("TRANSFER|"+a+"|"+b+"|USD|100.00|");
                command.execute("""
                        select ledger.post_financial_transaction('%s','shadow','%s','test','TRANSFER',
                            '%s','%s','USD',100,null,null,null)
                        """.formatted(u1,hash,a,b));
                try (var rows = command.executeQuery("select count(*) from pg_temp.accounts")) {
                    rows.next();
                    assertThat(rows.getInt(1)).isZero();
                }
                command.execute("drop table pg_temp.accounts");
            } finally {
                stmt.execute("revoke temp on database "+database+" from ledger_runtime");
            }
        }
        balance(a,"0");
        balance(b,"100");
    }

    @Test
    void ftc002ImmutableForBothRoles() throws Exception {
        fund(a,"100");
        transfer(u1,"immutable",a,b,"100");
        String before = snapshot();
        try (var runtime = pool.getConnection(); var privileged = DriverManager.getConnection(url,"ledger_migrator",OWNER)) {
            for (var table : List.of("ledger_entries","audit_logs","financial_transactions")) {
                for (var statement : List.of("delete from "+table,"truncate "+table+" cascade","update "+table+" set id=id")) {
                    reject(runtime,"42501",statement);
                    reject(privileged,"23001",statement);
                }
            }
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void ftc003DirectWrites() throws Exception {
        fund(a,"100");
        var before = snapshot();
        try (var db = pool.getConnection()) {
            reject(db,"42501","update accounts set balance=999999 where id='"+a+"'");
            reject(db,"42501","insert into ledger_entries default values");
            reject(db,"42501","insert into financial_transactions default values");
            reject(db,"42501","update users set role='ADMIN' where id='"+u1+"'");
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void ftc004NonzeroOpening() throws Exception {
        UUID fresh = user("CUSTOMER");
        var before = snapshot();
        try (var db = pool.getConnection()) {
            for (String amount : List.of("5000","-10")) {
                reject(db,"23514","""
                        insert into accounts(account_number,user_id,account_category,account_type,normal_balance,currency_code,balance)
                        values ('bad','%s','LIABILITY','CUSTOMER_CHECKING','CREDIT','USD',%s)
                        """.formatted(fresh,amount));
            }
        }
        assertThat(snapshot()).isEqualTo(before);
        assertThat(count("select count(*) from accounts where user_id=?",fresh)).isZero();
    }

    @Test
    void ftc005Metadata() throws Exception {
        fund(a,"100");
        var before = snapshot();
        try (var db = pool.getConnection()) {
            for (var change : List.of("currency_code='EUR'","account_category='ASSET'","account_type='SYSTEM_RESERVE'",
                    "user_id='"+u2+"'","allow_negative_balance=true","normal_balance='DEBIT'")) {
                reject(db,"42501","update accounts set "+change+" where id='"+a+"'");
            }
        }
        assertThat(snapshot()).isEqualTo(before);
        assertThat(sql.update("update accounts set status='FROZEN',updated_at=now(),version=version+1 where id=?",a)).isOne();
        balance(a,"100");
    }

    @Test
    void ftc006FinalKeys() throws Exception {
        fund(a,"100");
        transfer(u1,"locked",a,b,"10");
        var before = snapshot();
        try (var db = pool.getConnection()) {
            reject(db,"42501","delete from idempotency_keys");
            reject(db,"42501","truncate idempotency_keys");
            reject(db,"42501","update idempotency_keys set request_hash=repeat('0',64),response_body='{}'");
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void ftc007NoEscalation() throws Exception {
        try (var db = pool.getConnection()) {
            reject(db,"42501","alter table ledger_entries disable trigger all");
            reject(db,"42501","drop trigger trg_ledger_entries_immutable on ledger_entries");
            reject(db,"42501",sql.queryForObject("""
                    select pg_get_functiondef(oid) from pg_proc where proname='post_financial_transaction'
                    """,String.class));
            reject(db,"42501","set role ledger_migrator");
            reject(db,"42501","create table ledger.rogue_table (id int)");
            try (var stmt = db.createStatement()) {
                // PostgreSQL can report an ineffective GRANT as a warning instead of an exception.
                try {
                    stmt.execute("grant update(balance) on ledger.accounts to ledger_runtime");
                    assertThat(stmt.getWarnings().getSQLState()).isEqualTo("01007");
                } catch (SQLException denied) {
                    assertThat(denied.getSQLState()).isEqualTo("42501");
                }
            }
            reject(db,"42501","update accounts set balance=0");
        }
        assertThat(count("""
                select count(*) from pg_trigger t join pg_class c on t.tgrelid=c.oid
                where c.relnamespace='ledger'::regnamespace and t.tgenabled<>'O'
                """)).isZero();
    }

    private List<String> grants() {
        return sql.queryForList("""
                with acl as (
                    select relname::text object,relacl permissions from pg_class where relnamespace='ledger'::regnamespace
                    union all
                    select relname||'.'||attname,attacl from pg_attribute join pg_class on attrelid=pg_class.oid
                    where relnamespace='ledger'::regnamespace
                    union all
                    select proname,coalesce(proacl,acldefault('f',proowner)) from pg_proc where pronamespace='ledger'::regnamespace
                    union all
                    select 'schema',nspacl from pg_namespace where nspname='ledger'
                )
                select object||':'||privilege_type||case when is_grantable then '+' else '' end
                       ||case when grantee=0 then ':PUBLIC' else '' end
                from acl cross join lateral aclexplode(permissions)
                where grantee in (0,'ledger_runtime'::regrole)
                """,String.class);
    }

    @Test
    void exactPrivilegesSurviveProvisionAndDeploymentRepairsDrift() throws Exception {
        var allowed = List.of("schema:USAGE","users:SELECT","users:INSERT","users:UPDATE","currencies:SELECT",
                "accounts:SELECT","accounts:INSERT","accounts.status:UPDATE","accounts.version:UPDATE",
                "accounts.updated_at:UPDATE","audit_logs:SELECT","audit_logs:INSERT","financial_transactions:SELECT",
                "ledger_entries:SELECT","idempotency_keys:SELECT","idempotency_keys:INSERT","reconciliation_runs:SELECT",
                "reconciliation_runs:INSERT","reconciliation_runs:UPDATE",
                "post_financial_transaction:EXECUTE","post_reversal_transaction:EXECUTE");
        assertThat(grants()).containsExactlyInAnyOrderElementsOf(allowed);
        provision(database);
        assertThat(grants()).containsExactlyInAnyOrderElementsOf(allowed);
        int historySize = owner.queryForObject("select count(*) from ledger.flyway_schema_history", Integer.class);
        owner.execute("create sequence ledger.drift_sequence");
        owner.execute("grant usage on sequence ledger.drift_sequence to ledger_runtime, public");
        owner.execute("grant update(balance) on ledger.accounts to ledger_runtime");
        owner.execute("grant delete on ledger.ledger_entries to ledger_runtime");
        owner.execute("grant execute on function ledger.apply_posting to ledger_runtime");
        owner.execute("grant select on ledger.users to public");
        assertThat(grants()).contains("accounts.balance:UPDATE","ledger_entries:DELETE","apply_posting:EXECUTE","users:SELECT:PUBLIC");
        provision(database);
        assertThat(grants()).contains("accounts.balance:UPDATE");
        migrate(url);
        assertThat(grants()).containsExactlyInAnyOrderElementsOf(allowed);
        // Reintroduce drift and rerun the same migrations immediately, with no version or timestamp changes.
        owner.execute("grant delete on ledger.audit_logs to ledger_runtime");
        owner.execute("grant select(email) on ledger.users to public");
        migrate(url);
        assertThat(grants()).containsExactlyInAnyOrderElementsOf(allowed);
        assertThat(owner.queryForObject("select count(*) from ledger.flyway_schema_history", Integer.class))
                .isEqualTo(historySize);
        try (var db = pool.getConnection()) {
            reject(db,"42501","update ledger.accounts set balance=999");
            reject(db,"42501","delete from ledger.ledger_entries");
            reject(db,"42501","select * from ledger.flyway_schema_history");
        }
        fund(a,"15");
        balance(a,"15");
    }

    @Test
    void callbackFailureFailsEvenWithNoPendingMigrations() throws Exception {
        try (var db = DriverManager.getConnection(url,"finledger",ADMIN); var sql = db.createStatement()) {
            sql.execute("create table ledger.foreign_owner_probe(id int)");
        }
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> migrate(url))
                .isInstanceOf(org.flywaydb.core.api.FlywayException.class)
                .hasStackTraceContaining("Ledger privilege policy requires migration ownership");
    }
}
