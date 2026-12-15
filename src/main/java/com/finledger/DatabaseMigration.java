package com.finledger;

import org.flywaydb.core.Flyway;

final class DatabaseMigration {
    private DatabaseMigration() {}

    static void run(String url, String password) {
        Flyway.configure()
                .dataSource(url, "ledger_migrator", password)
                .defaultSchema("ledger")
                .schemas("ledger")
                .createSchemas(false)
                .baselineOnMigrate(false)
                .cleanDisabled(true)
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }
}
