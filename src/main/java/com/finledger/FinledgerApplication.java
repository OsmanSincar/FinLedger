package com.finledger;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class FinledgerApplication {

	public static void main(String[] args) {
		if (args.length == 1 && "migrate".equals(args[0])) {
			DatabaseMigration.run("jdbc:postgresql://postgres:5432/" + System.getenv("POSTGRES_DB"),
					System.getenv("MIGRATION_PASSWORD"));
			return;
		}
		SpringApplication.run(FinledgerApplication.class, args);
	}

}
