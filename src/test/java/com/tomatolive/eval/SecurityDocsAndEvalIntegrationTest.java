package com.tomatolive.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomatolive.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M1 docs + feature-gated eval actor hook (enabled for this Spring context).
 */
class SecurityDocsAndEvalIntegrationTest extends IntegrationTestBase {

    @Test
    void interactiveOpenApiDocsArePubliclyServed() {
        HttpResult home = get("/", null);
        assertEquals(200, home.status(), "GET / should redirect to the public Swagger UI");
        assertTrue(home.body().toLowerCase().contains("swagger"),
                "the root URL should land on Swagger UI");

        HttpResult docs = get("/docs", null);
        assertEquals(200, docs.status(), "GET /docs should serve Swagger UI (possibly after redirect)");
        String html = docs.body().toLowerCase();
        assertTrue(html.contains("swagger") || html.contains("openapi"),
                "Swagger UI HTML expected at /docs");

        HttpResult openApi = get("/api-docs", null);
        assertEquals(200, openApi.status(), openApi.body());
        assertNotNull(openApi.json());
        assertEquals("Tomato Live API", openApi.json().path("info").path("title").asText());
        JsonNode paths = openApi.json().path("paths");
        assertTrue(paths.has("/api/orders"), "POST /api/orders documented");
        assertTrue(paths.has("/api/orders/{id}/status"));
        assertTrue(paths.has("/api/orders/{id}/track"));
        assertTrue(paths.has("/api/riders/{id}/location"));
        assertTrue(paths.has("/api/riders/{id}/offers"));
        assertTrue(paths.has("/api/riders/{id}/offers/{offerId}/accept"));
        assertTrue(paths.has("/api/payments/webhook"));
        assertTrue(paths.has("/api/support/ask"));
        assertTrue(paths.has("/api/eval/actors"));
    }

    @Test
    void evalHookProvisionsSingleAndBatchActorsWithUsableTokens() {
        // Single actor: returned directly with both token aliases and role-specific ids.
        Map<String, Object> single = new LinkedHashMap<>();
        single.put("role", "rider");
        single.put("capacity", 2);
        HttpResult singleResult = post("/api/eval/actors", null, single);
        assertEquals(201, singleResult.status(), singleResult.body());
        JsonNode actor = singleResult.json();
        assertNotNull(actor.get("token"));
        assertEquals(actor.get("token").asText(), actor.get("access_token").asText());
        assertEquals(actor.get("id").asText(), actor.get("actor_id").asText());
        assertEquals(actor.get("id").asText(), actor.get("user_id").asText());
        assertEquals(actor.get("id").asText(), actor.get("rider_id").asText());
        assertEquals("RIDER", actor.get("role").asText());
        assertEquals(2, actor.get("capacity").asInt());
        assertEquals("BIKE", actor.get("vehicle_type").asText());

        String riderId = actor.get("id").asText();
        String riderToken = actor.get("token").asText();
        HttpResult ping = post("/api/riders/" + riderId + "/location", riderToken,
                Map.of("lat", RESTAURANT_LAT + 0.001, "lng", RESTAURANT_LNG + 0.001));
        assertEquals(200, ping.status(), ping.body());
        assertTrue(ping.json().get("online").asBoolean());

        // Batch via count.
        Map<String, Object> counted = new LinkedHashMap<>();
        counted.put("role", "rider");
        counted.put("count", 3);
        counted.put("capacity", 1);
        HttpResult batchResult = post("/api/eval/actors", null, counted);
        assertEquals(201, batchResult.status(), batchResult.body());
        JsonNode actors = batchResult.json().get("actors");
        assertEquals(3, actors.size());
        Set<String> ids = new HashSet<>();
        for (JsonNode item : actors) {
            ids.add(item.get("id").asText());
            assertNotNull(item.get("token"));
            assertEquals(1, item.get("capacity").asInt());
        }
        assertEquals(3, ids.size(), "each counted actor must receive a distinct id");

        // Batch via actors array with mixed roles.
        Map<String, Object> arrayBody = new LinkedHashMap<>();
        arrayBody.put("actors", List.of(
                Map.of("role", "customer"),
                Map.of("role", "restaurant", "restaurant_name", "Eval Bistro", "lat", 12.98, "lng", 77.60)));
        HttpResult mixedResult = post("/api/eval/actors", null, arrayBody);
        assertEquals(201, mixedResult.status(), mixedResult.body());
        JsonNode mixed = mixedResult.json().get("actors");
        assertEquals(2, mixed.size());
        assertEquals("CUSTOMER", mixed.get(0).get("role").asText());
        assertEquals(mixed.get(0).get("id").asText(), mixed.get(0).get("customer_id").asText());
        assertEquals("RESTAURANT", mixed.get(1).get("role").asText());
        assertEquals(mixed.get(1).get("id").asText(), mixed.get(1).get("restaurant_id").asText());
        assertEquals("Eval Bistro", mixed.get(1).get("restaurant_name").asText());

        // Provisioned actors can authenticate like normal users.
        String email = actors.get(0).get("email").asText();
        HttpResult login = post("/api/auth/login", null, Map.of("email", email, "password", DEMO_PASSWORD));
        assertEquals(200, login.status(), login.body());
        assertEquals(actors.get(0).get("id").asText(), login.json().get("id").asText());
    }

    @Test
    void invalidEvalActorRequestsAreRejectedWithValidationEnvelope() {
        HttpResult tooMany = post("/api/eval/actors", null, Map.of("role", "rider", "count", 501));
        assertEquals(400, tooMany.status(), tooMany.body());
        assertEquals("VALIDATION_ERROR", tooMany.errorCode());

        HttpResult badRole = post("/api/eval/actors", null, Map.of("role", "wizard"));
        assertEquals(400, badRole.status(), badRole.body());
        assertEquals("VALIDATION_ERROR", badRole.errorCode());

        List<Map<String, Object>> emptyActors = new ArrayList<>();
        HttpResult empty = post("/api/eval/actors", null, Map.of("actors", emptyActors));
        assertEquals(400, empty.status(), empty.body());
        assertEquals("VALIDATION_ERROR", empty.errorCode());

        HttpResult badCapacity = post("/api/eval/actors", null, Map.of("role", "rider", "capacity", 0));
        assertEquals(400, badCapacity.status(), badCapacity.body());
        assertEquals("VALIDATION_ERROR", badCapacity.errorCode());
    }
}
