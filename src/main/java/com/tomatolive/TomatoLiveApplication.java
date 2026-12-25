package com.tomatolive;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Single deployable Spring Boot application for Tomato Live.
 *
 * <p>Modules live under {@code com.tomatolive.*}; business state is kept in PostgreSQL while
 * Redis provides presence, geo lookup and the asynchronous dispatch queue.</p>
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class TomatoLiveApplication {

    public static void main(String[] args) {
        SpringApplication.run(TomatoLiveApplication.class, args);
    }
}
