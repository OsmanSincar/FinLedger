package com.finledger;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class FinledgerApplication {

	public static void main(String[] args) {
		if (args.length == 1 && "migrate".equals(args[0])) {
			DatabaseMigration.runFromEnvironment(System::getenv);
			return;
		}
		SpringApplication.run(FinledgerApplication.class, args);
	}

}
