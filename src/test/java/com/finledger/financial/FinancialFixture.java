package com.finledger.financial;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

abstract class FinancialFixture {
    static final String ADMIN = UUID.randomUUID().toString();
    static final String OWNER = UUID.randomUUID().toString();
    static final String WEB = UUID.randomUUID().toString();
    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:17")
            .withDatabaseName("finance_template").withUsername("finledger").withPassword(ADMIN)
            .withEnv("PGPASSWORD", ADMIN).withEnv("MIGRATION_PASSWORD", OWNER).withEnv("RUNTIME_PASSWORD", WEB)
            .withCopyFileToContainer(MountableFile.forHostPath("ops/provision.sql"), "/provision.sql");

    static void provision(String name) throws Exception {
        var result = DB.execInContainer("psql", "-X", "-U", "finledger", "-d", name, "-f", "/provision.sql");
        assertThat(result.getExitCode()).isZero();
    }

    static void migrate(String url) {
        Flyway.configure().dataSource(url,"ledger_migrator",OWNER).schemas("ledger").defaultSchema("ledger")
                .createSchemas(false).cleanDisabled(true).load().migrate();
    }

    @BeforeAll
    static void start() throws Exception {
        DB.start();
        provision(DB.getDatabaseName());
        migrate(DB.getJdbcUrl());
    }

    @AfterAll
    static void stop() {
        DB.stop();
    }

    final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    final ThreadLocal<UUID> identity = new ThreadLocal<>();
    final ObjectMapper json = new ObjectMapper();
    HikariDataSource pool;
    JdbcTemplate sql;
    JdbcTemplate owner;
    String url;
    String database;
    UUID admin, u1, u2, a, b, c, reserve;
    PostingService post;
    AccountService accounts;
    ReconciliationService reconciliation;

    @BeforeEach
    void setup() throws Exception {
        database = "case_" + UUID.randomUUID().toString().replace("-", "");
        try (var adminDb = DriverManager.getConnection(DB.getJdbcUrl().replace("finance_template","postgres"),
                "finledger", ADMIN); var ddl = adminDb.createStatement()) {
            ddl.execute("create database " + database + " template finance_template");
        }
        url = DB.getJdbcUrl().replace("finance_template",database);
        provision(database);
        owner = new JdbcTemplate(new DriverManagerDataSource(url,"ledger_migrator",OWNER));
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername("ledger_runtime");
        config.setPassword(WEB);
        config.setMaximumPoolSize(4);
        config.setConnectionTimeout(5000);
        pool = new HikariDataSource(config);
        sql = new JdbcTemplate(pool);
        assertThat(count("""
                select count(*) from pg_proc where pronamespace='ledger'::regnamespace
                 and proname in ('post_financial_transaction','post_reversal_transaction') and prosecdef
                """)).as("Both financial posting functions are required").isEqualTo(2);
        assertThat(count("""
                select count(*) from pg_tables where schemaname='ledger' and tablename in
                ('users','accounts','currencies','financial_transactions','ledger_entries',
                 'idempotency_keys','audit_logs','reconciliation_runs')
                """)).as("All eight financial tables are required").isEqualTo(8);
        var access = new FinancialAccess(sql, Optional.of(identity::get));
        var audit = new FinancialAudit(sql, metrics);
        var work = new FinancialWork(sql, access, audit, metrics);
        post = new PostingService(work, access, sql, json);
        accounts = new AccountService(sql, access, work, audit);
        reconciliation = new ReconciliationService(sql, access, audit, work);
        admin = user("ADMIN");
        u1 = user("CUSTOMER");
        u2 = user("CUSTOMER");
        a = account(u1,"USD");
        b = account(u2,"USD");
        c = account(u2,"USD");
        reserve = sql.queryForObject("select id from accounts where account_number='SYS-RESERVE-USD'",UUID.class);
        identity.set(admin);
    }

    @AfterEach
    void checkCommittedState() {
        try {
            // Independent read after all workers have returned. Every header must have one final key and audit.
            assertThat(count("""
                    select count(*) from financial_transactions t
                    left join idempotency_keys k on k.transaction_id=t.id
                    where t.status='PENDING' or k.id is null or k.status='IN_PROGRESS'
                      or (t.status='FAILED')<>(k.status='FAILED')
                      or (select count(*) from ledger_entries e where e.transaction_id=t.id)
                          <> case when t.status='FAILED' then 0 else 2 end
                      or (select count(*) from audit_logs l where l.entity_id=t.id and l.outcome=
                          case when t.status='FAILED' then 'FAILURE' else 'SUCCESS' end)<>1
                    """)).isZero();
            assertThat(count("select count(*) from idempotency_keys where status='IN_PROGRESS'")).isZero();
            assertThat(count("select count(*) from accounts where user_id is not null and balance<0")).isZero();
        } finally {
            identity.remove();
            pool.close();
            metrics.close();
        }
    }

    UUID user(String role) {
        return owner.queryForObject("""
                insert into users(email,full_name,password_hash,role)
                values (gen_random_uuid()::text,'Fixture',gen_random_uuid()::text,?) returning id
                """,UUID.class,role);
    }

    UUID account(UUID user, String currency) {
        identity.set(user);
        return accounts.create(AccountService.Type.CUSTOMER_CHECKING, Money.Currency.valueOf(currency));
    }

    Money usd(String amount) {
        return Money.parse(amount,"USD");
    }

    void fund(UUID id, String amount) {
        identity.set(admin);
        assertThat(post.opening("open-"+id,id,usd(amount),null).status()).isEqualTo(201);
    }

    PostingService.Result transfer(UUID actor, String key, UUID from, UUID to, String amount) {
        identity.set(actor);
        return post.transfer(key,from,to,usd(amount),null);
    }

    int count(String query, Object... args) {
        return sql.queryForObject(query,Integer.class,args);
    }

    void balance(UUID id, String expected) {
        assertThat(sql.queryForObject("select balance from accounts where id=?",java.math.BigDecimal.class,id))
                .isEqualByComparingTo(expected);
    }

    String snapshot() {
        return sql.queryForObject("""
                select md5(string_agg(data,'|' order by data)) from (
                    select row_to_json(a)::text data from accounts a union all
                    select row_to_json(t)::text from financial_transactions t union all
                    select row_to_json(e)::text from ledger_entries e union all
                    select row_to_json(k)::text from idempotency_keys k union all
                    select row_to_json(l)::text from audit_logs l
                ) s
                """,String.class);
    }

    void reject(Connection connection, String state, String statement) throws Exception {
        try (var command = connection.createStatement()) {
            SQLException failure = assertThrows(SQLException.class, () -> command.execute(statement), statement);
            assertThat(failure.getSQLState()).as(statement).isEqualTo(state);
        }
    }

    List<PostingService.Result> race(int workers, IntFunction<PostingService.Result> action) throws Exception {
        var gate = new CyclicBarrier(workers);
        var done = new CountDownLatch(workers);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<PostingService.Result>> futures = IntStream.range(0,workers).mapToObj(i ->
                    threads.submit((Callable<PostingService.Result>) () -> {
                        try {
                            gate.await(5,TimeUnit.SECONDS);
                            return action.apply(i);
                        } finally {
                            done.countDown();
                        }
                    })).toList();
            assertThat(done.await(15,TimeUnit.SECONDS)).isTrue();
            var results = new java.util.ArrayList<PostingService.Result>();
            for (var future : futures) results.add(future.get());
            return results;
        }
    }
}
