package com.camelpay;

import org.springframework.boot.SpringApplication;

public class TestCamelpayApplication {

	public static void main(String[] args) {
		SpringApplication.from(CamelpayApplication::main).with(TestcontainersConfiguration.class).run(args);
	}

}
