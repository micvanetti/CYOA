package com.adventuregame;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class AdventureGameApplication {
    public static void main(String[] args) {
        SpringApplication.run(AdventureGameApplication.class, args);
    }
}
