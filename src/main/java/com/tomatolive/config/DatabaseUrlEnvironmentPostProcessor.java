package com.tomatolive.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Normalises PaaS-style PostgreSQL URLs into JDBC settings.
 *
 * <p>Managed platforms such as Render, Railway and Heroku expose the database as a
 * {@code postgres://user:password@host:port/database} (or {@code postgresql://…}) environment
 * variable, while pgjdbc requires a {@code jdbc:postgresql://host:port/database} URL and does not
 * understand credentials inside the URL authority. When {@code SPRING_DATASOURCE_URL} or
 * {@code DATABASE_URL} contains a plain PostgreSQL URL, this post-processor:</p>
 * <ul>
 *   <li>rewrites the scheme to {@code jdbc:postgresql://} and strips the {@code user:password@}
 *       userinfo from the URL, and</li>
 *   <li>extracts the percent-decoded credentials into {@code spring.datasource.username} and
 *       {@code spring.datasource.password}, so Hikari connects with the right account and the URL
 *       stays a plain {@code host:port/database} JDBC URL.</li>
 * </ul>
 *
 * <p>A value that is already a JDBC URL, or absent entirely, is left untouched so local setups and
 * tests keep working exactly as before.</p>
 */
public class DatabaseUrlEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    private static final String PROPERTY_SOURCE_NAME = "tomatoNormalizedDatabaseUrl";
    private static final String POSTGRES_SCHEME = "postgresql://";
    private static final String SHORT_POSTGRES_SCHEME = "postgres://";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String raw = firstNonBlank(
                environment.getProperty("SPRING_DATASOURCE_URL"),
                environment.getProperty("spring.datasource.url"),
                environment.getProperty("DATABASE_URL"),
                environment.getProperty("database.url"));
        if (raw == null) {
            return;
        }
        raw = raw.trim();
        if (raw.regionMatches(true, 0, "jdbc:", 0, 5) || !looksLikePostgresUrl(raw)) {
            return;
        }

        Map<String, Object> overrides = new LinkedHashMap<>();
        overrides.put("spring.datasource.url", toJdbcUrl(raw));

        String[] userInfo = extractUserInfo(raw);
        if (userInfo != null) {
            String username = decode(userInfo[0]);
            String password = userInfo.length > 1 ? decode(userInfo[1]) : null;
            if (!username.isEmpty()) {
                overrides.put("spring.datasource.username", username);
            }
            if (password != null) {
                overrides.put("spring.datasource.password", password);
            }
        }

        environment.getPropertySources().addFirst(new MapPropertySource(PROPERTY_SOURCE_NAME, overrides));
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static boolean looksLikePostgresUrl(String value) {
        return value.regionMatches(true, 0, POSTGRES_SCHEME, 0, POSTGRES_SCHEME.length())
                || value.regionMatches(true, 0, SHORT_POSTGRES_SCHEME, 0, SHORT_POSTGRES_SCHEME.length());
    }

    /**
     * Returns the {@code user[:password]} part of the URL authority, or {@code null} when the URL
     * carries no credentials. The result is still percent-encoded.
     */
    private static String[] extractUserInfo(String raw) {
        int schemeEnd = raw.indexOf("://");
        if (schemeEnd < 0) {
            return null;
        }
        int authorityStart = schemeEnd + 3;
        int authorityEnd = authorityEnd(raw, authorityStart);
        int at = raw.lastIndexOf('@', authorityEnd - 1);
        if (at < authorityStart) {
            return null;
        }
        String userInfo = raw.substring(authorityStart, at);
        int colon = userInfo.indexOf(':');
        if (colon < 0) {
            return new String[]{userInfo};
        }
        return new String[]{userInfo.substring(0, colon), userInfo.substring(colon + 1)};
    }

    private static int authorityEnd(String value, int authorityStart) {
        int end = value.length();
        for (int i = authorityStart; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        return end;
    }

    /**
     * Converts {@code postgres://…} / {@code postgresql://…} to a credential-free pgjdbc URL,
     * keeping host, port, database and query parameters. Already-JDBC URLs are returned unchanged.
     */
    public static String toJdbcUrl(String raw) {
        String value = raw.trim();
        if (value.regionMatches(true, 0, "jdbc:", 0, 5)) {
            return value;
        }
        String afterScheme;
        if (value.regionMatches(true, 0, POSTGRES_SCHEME, 0, POSTGRES_SCHEME.length())) {
            afterScheme = value.substring(POSTGRES_SCHEME.length());
        } else if (value.regionMatches(true, 0, SHORT_POSTGRES_SCHEME, 0, SHORT_POSTGRES_SCHEME.length())) {
            afterScheme = value.substring(SHORT_POSTGRES_SCHEME.length());
        } else {
            return value;
        }
        int end = afterScheme.length();
        for (int i = 0; i < afterScheme.length(); i++) {
            char c = afterScheme.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        String authority = afterScheme.substring(0, end);
        int at = authority.lastIndexOf('@');
        String hostPart = at >= 0 ? authority.substring(at + 1) : authority;
        return "jdbc:postgresql://" + hostPart + afterScheme.substring(end);
    }

    private static String decode(String value) {
        // URLDecoder treats '+' as a space (form encoding); userinfo uses literal '+' characters.
        try {
            return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformedEscape) {
            return value;
        }
    }

    @Override
    public int getOrder() {
        // Runs after ConfigDataEnvironmentPostProcessor has loaded application.yml.
        return Ordered.LOWEST_PRECEDENCE;
    }
}
