package com.tomatolive.auth;

import com.tomatolive.config.TomatoProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Seeds documented demo accounts idempotently. Disable with {@code DEMO_DATA_ENABLED=false}.
 * All demo accounts share the password {@code Password123!}.
 */
@Component
public class DataSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DataSeeder.class);
    public static final String DEMO_PASSWORD = "Password123!";

    private final TomatoProperties properties;
    private final AccountService accountService;

    public DataSeeder(TomatoProperties properties, AccountService accountService) {
        this.properties = properties;
        this.accountService = accountService;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.getDemoData().isEnabled()) {
            log.info("Demo data seeding is disabled");
            return;
        }
        accountService.ensureActor(UserRole.CUSTOMER, "customer@tomatolive.test", DEMO_PASSWORD,
                "Demo Customer", null, null, null, null, null, null);
        accountService.ensureActor(UserRole.RESTAURANT, "restaurant@tomatolive.test", DEMO_PASSWORD,
                "Demo Restaurant", null, null, "Tomato Live Kitchen",
                "12 Tomato Lane, Bengaluru", 12.9716, 77.5946);
        accountService.ensureActor(UserRole.RIDER, "rider@tomatolive.test", DEMO_PASSWORD,
                "Demo Rider", 3, "BIKE", null, null, null, null);
        accountService.ensureActor(UserRole.ADMIN, "admin@tomatolive.test", DEMO_PASSWORD,
                "Demo Admin", null, null, null, null, null, null);
        log.info("Demo accounts ready: customer@, restaurant@, rider@, admin@tomatolive.test");
    }
}
