package com.camelpay;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class CamelpayApplication {

	public static void main(String[] args) {
		SpringApplication.run(CamelpayApplication.class, args);
	}

}
