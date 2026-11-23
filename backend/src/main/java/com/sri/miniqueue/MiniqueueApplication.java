package com.sri.miniqueue;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class MiniqueueApplication {

	public static void main(String[] args) {
		SpringApplication.run(MiniqueueApplication.class, args);
	}

}