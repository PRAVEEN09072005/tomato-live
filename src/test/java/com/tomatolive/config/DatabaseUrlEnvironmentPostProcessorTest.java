package com.tomatolive.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Unit tests for the PaaS database URL normaliser used on Render/Railway/Heroku-style platforms.
 */
class DatabaseUrlEnvironmentPostProcessorTest {

    private final DatabaseUrlEnvironmentPostProcessor processor = new DatabaseUrlEnvironmentPostProcessor();

    @Test
    void rewritesPostgresUrlStripsCredentialsAndDecodesUserInfo() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("DATABASE_URL", "postgres://tomato:p%40ss%2Bword@dpg-abc-a:5432/tomato_live");

        processor.postProcessEnvironment(env, null);

        // pgjdbc does not accept userinfo in the URL authority; credentials go into properties.
        assertEquals("jdbc:postgresql://dpg-abc-a:5432/tomato_live",
                env.getProperty("spring.datasource.url"));
        assertEquals("tomato", env.getProperty("spring.datasource.username"));
        assertEquals("p@ss+word", env.getProperty("spring.datasource.password"));
    }

    @Test
    void rewritesPostgresqlUrlWithQueryParameters() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("SPRING_DATASOURCE_URL",
                "postgresql://app%20user:s3cret@db.example.com:6432/tomato?sslmode=require");

        processor.postProcessEnvironment(env, null);

        assertEquals("jdbc:postgresql://db.example.com:6432/tomato?sslmode=require",
                env.getProperty("spring.datasource.url"));
        assertEquals("app user", env.getProperty("spring.datasource.username"));
        assertEquals("s3cret", env.getProperty("spring.datasource.password"));
    }

    @Test
    void passwordMayContainLiteralAtSign() {
        assertEquals("jdbc:postgresql://db.internal:5432/tomato?sslmode=prefer",
                DatabaseUrlEnvironmentPostProcessor.toJdbcUrl(
                        "postgres://tomato:p@ss@db.internal:5432/tomato?sslmode=prefer"));

        MockEnvironment env = new MockEnvironment();
        env.setProperty("DATABASE_URL", "postgres://tomato:p@ss@db.internal:5432/tomato?sslmode=prefer");
        processor.postProcessEnvironment(env, null);
        assertEquals("tomato", env.getProperty("spring.datasource.username"));
        assertEquals("p@ss", env.getProperty("spring.datasource.password"));
    }

    @Test
    void leavesUrlWithoutCredentialsIntact() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("DATABASE_URL", "postgresql://localhost:5432/tomato_live?sslmode=disable");

        processor.postProcessEnvironment(env, null);

        assertEquals("jdbc:postgresql://localhost:5432/tomato_live?sslmode=disable",
                env.getProperty("spring.datasource.url"));
        assertNull(env.getProperty("spring.datasource.username"));
        assertNull(env.getProperty("spring.datasource.password"));
    }

    @Test
    void leavesJdbcUrlsAndMissingConfigurationUntouched() {
        MockEnvironment jdbcEnv = new MockEnvironment();
        jdbcEnv.setProperty("DATABASE_URL", "jdbc:postgresql://localhost:5432/tomato_live");
        jdbcEnv.setProperty("spring.datasource.url", "jdbc:postgresql://localhost:5432/tomato_live");
        processor.postProcessEnvironment(jdbcEnv, null);
        assertEquals("jdbc:postgresql://localhost:5432/tomato_live", jdbcEnv.getProperty("spring.datasource.url"));
        assertEquals("jdbc:postgresql://localhost:5432/tomato_live", jdbcEnv.getProperty("DATABASE_URL"));
        assertNull(jdbcEnv.getProperty("spring.datasource.username"));

        MockEnvironment emptyEnv = new MockEnvironment();
        processor.postProcessEnvironment(emptyEnv, null);
        assertNull(emptyEnv.getProperty("spring.datasource.url"));
    }
}
