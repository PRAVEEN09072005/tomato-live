package com.tomatolive.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** OpenAPI metadata rendered by SpringDoc at {@code /docs}. */
@Configuration
public class OpenApiConfig {

    public static final String BEARER_SCHEME = "bearerAuth";

    @Bean
    public OpenAPI tomatoLiveOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("Tomato Live API")
                        .version("1.0.0")
                        .description("""
                                High-concurrency food order dispatch, payment verification and live tracking backend.

                                **Authentication:** obtain a JWT from `POST /api/auth/login` (or `POST /api/auth/register`) and click **Authorize**.
                                For SSE tracking, the token may also be supplied as `?token=<jwt>`.

                                **Errors:** every non-2xx response uses `{ "error": { "code", "message", "details" } }`.
                                """)
                        .contact(new Contact().name("Tomato Live Engineering"))
                        .license(new License().name("MIT")))
                .components(new Components().addSecuritySchemes(BEARER_SCHEME,
                        new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT")
                                .description("JWT access token")))
                .addSecurityItem(new SecurityRequirement().addList(BEARER_SCHEME));
    }
}
