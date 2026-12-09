package com.ledgerswitch.mockpsp;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class MockPspApplication {

    public static void main(String[] args) {
        SpringApplication.run(MockPspApplication.class, args);
    }
}
