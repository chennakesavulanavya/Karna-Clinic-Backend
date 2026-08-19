package com.karnaclinic;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
public class KarnaClinicBackendApplication {

	public static void main(String[] args) {
		SpringApplication.run(KarnaClinicBackendApplication.class, args);
	}

}
