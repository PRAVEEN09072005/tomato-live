package com.tomatolive.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomatolive.auth.AccountService;
import com.tomatolive.auth.ActorResponse;
import com.tomatolive.auth.DataSeeder;
import com.tomatolive.auth.UserRole;
import com.tomatolive.common.ApiException;
import com.tomatolive.common.ErrorCode;
import com.tomatolive.config.TomatoProperties;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Evaluation-only actor provisioning hook.
 *
 * <p>Disabled by default. It exists only when {@code ENABLE_EVAL_HOOKS=true}
 * ({@code tomato.eval.enabled}); otherwise the endpoint returns 404 exactly like an unknown route.</p>
 *
 * <p>Accepted forms:</p>
 * <pre>
 * {"role":"rider","capacity":2}                       → one actor object (token at top level)
 * {"actors":[{"role":"customer"},{"role":"rider"}]}    → {"actors":[...]}
 * {"role":"rider","count":10}                          → {"actors":[...]} (batch)
 * [{"role":"customer"},{"role":"restaurant"}]          → {"actors":[...]}
 * </pre>
 *
 * <p>Every call returns a ready-to-use JWT. {@code id}/{@code actor_id}/{@code user_id} are the
 * same UUID, and role-specific aliases ({@code customer_id}, {@code restaurant_id},
 * {@code rider_id}) are populated when applicable. Omitted emails are generated uniquely;
 * omitted passwords default to the demo password. Specifying an existing email returns that
 * existing actor (idempotent provisioning).</p>
 */
@RestController
@RequestMapping("/api/eval")
@Tag(name = "Eval Hooks", description = "Evaluation actor provisioning (requires ENABLE_EVAL_HOOKS=true)")
public class EvalActorController {

    private static final int MAX_ACTORS_PER_REQUEST = 500;

    private final TomatoProperties properties;
    private final AccountService accountService;

    public EvalActorController(TomatoProperties properties, AccountService accountService) {
        this.properties = properties;
        this.accountService = accountService;
    }

    @PostMapping("/actors")
    @SecurityRequirements
    @Operation(summary = "Provision evaluation actors and return JWT(s)",
            description = "Gated by ENABLE_EVAL_HOOKS=true; returns 404 when disabled. "
                    + "Single-actor requests return the actor object directly. Batch requests "
                    + "(actors array, root array, or count > 1) return {\"actors\": [...]}.")
    public ResponseEntity<?> createActors(@RequestBody JsonNode body) {
        if (!properties.getEval().isEnabled()) {
            throw ApiException.notFound("Not found");
        }
        if (body == null || body.isNull()) {
            throw validation("Request body is required", "body");
        }

        List<JsonNode> specs = new ArrayList<>();
        List<String> emailOverrides = new ArrayList<>();
        boolean batch;

        if (body.isArray()) {
            batch = true;
            body.forEach(specs::add);
            specs.forEach(node -> emailOverrides.add(null));
        } else if (body.isObject() && body.has("actors")) {
            batch = true;
            JsonNode actorsNode = body.get("actors");
            if (!actorsNode.isArray()) {
                throw validation("actors must be an array", "actors");
            }
            actorsNode.forEach(specs::add);
            specs.forEach(node -> emailOverrides.add(null));
        } else if (body.isObject() && body.has("count") && readCount(body) > 1) {
            batch = true;
            int count = readCount(body);
            String explicitEmail = text(body, "email");
            for (int i = 0; i < count; i++) {
                specs.add(body);
                emailOverrides.add(countEmail(explicitEmail, i + 1));
            }
        } else if (body.isObject()) {
            batch = false;
            specs.add(body);
            emailOverrides.add(null);
        } else {
            throw validation("Body must be an actor object or an array of actor objects", "body");
        }

        if (specs.isEmpty()) {
            throw validation("At least one actor specification is required", "actors");
        }
        if (specs.size() > MAX_ACTORS_PER_REQUEST) {
            throw validation("At most " + MAX_ACTORS_PER_REQUEST + " actors may be provisioned per request", "actors");
        }

        List<ActorResponse> actors = new ArrayList<>(specs.size());
        for (int i = 0; i < specs.size(); i++) {
            JsonNode spec = specs.get(i);
            if (spec == null || !spec.isObject()) {
                throw validation("Each actor specification must be a JSON object", "actors[" + i + "]");
            }
            actors.add(provision(spec, emailOverrides.get(i)));
        }

        if (batch) {
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("actors", actors);
            return ResponseEntity.status(HttpStatus.CREATED).body(response);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(actors.getFirst());
    }

    private ActorResponse provision(JsonNode spec, String emailOverride) {
        String rawRole = text(spec, "role", "type", "actor_type", "actorType", "user_role", "userRole", "kind");
        UserRole role;
        try {
            role = UserRole.from(rawRole == null || rawRole.isBlank() ? "customer" : rawRole);
        } catch (IllegalArgumentException ex) {
            throw validation("role must be one of customer, restaurant, rider, admin", "role");
        }

        String email = emailOverride != null && !emailOverride.isBlank() ? emailOverride : text(spec, "email");
        if (email == null || email.isBlank()) {
            email = "eval-" + role.name().toLowerCase(Locale.ROOT) + "-"
                    + UUID.randomUUID().toString().substring(0, 12) + "@tomatolive.test";
        }

        String password = text(spec, "password");
        if (password == null || password.isBlank()) {
            password = DataSeeder.DEMO_PASSWORD;
        }

        String name = text(spec, "full_name", "fullName", "name", "display_name", "displayName");
        if (name == null || name.isBlank()) {
            name = "Eval " + capitalize(role.name());
        }

        String restaurantName = text(spec, "restaurant_name", "restaurantName", "business_name", "businessName");
        String address = text(spec, "address", "restaurant_address", "restaurantAddress");
        Double lat = doubleValue(spec, "lat", "latitude", "restaurant_lat", "restaurantLat");
        Double lng = doubleValue(spec, "lng", "longitude", "lon", "restaurant_lng", "restaurantLng");

        Integer capacity = null;
        if (role == UserRole.RIDER) {
            Integer parsed = intValue(spec, "capacity", "max_capacity", "maxCapacity", "order_capacity");
            capacity = parsed == null ? 3 : parsed;
            if (capacity < 1 || capacity > 100) {
                throw validation("capacity must be between 1 and 100", "capacity");
            }
        }
        String vehicle = text(spec, "vehicle_type", "vehicleType", "vehicle");

        return accountService.ensureActor(role, email.trim().toLowerCase(Locale.ROOT), password, name.trim(),
                capacity, vehicle, restaurantName, address, lat, lng);
    }

    private static int readCount(JsonNode body) {
        JsonNode countNode = body.get("count");
        if (countNode == null || !countNode.canConvertToInt() || !countNode.isIntegralNumber()) {
            throw validation("count must be an integer between 1 and " + MAX_ACTORS_PER_REQUEST, "count");
        }
        int count = countNode.asInt();
        if (count < 1 || count > MAX_ACTORS_PER_REQUEST) {
            throw validation("count must be between 1 and " + MAX_ACTORS_PER_REQUEST, "count");
        }
        return count;
    }

    private static String countEmail(String explicitEmail, int ordinal) {
        if (explicitEmail == null || explicitEmail.isBlank()) {
            return null;
        }
        String email = explicitEmail.trim();
        int at = email.lastIndexOf('@');
        if (at <= 0) {
            return null;
        }
        return email.substring(0, at) + "+" + ordinal + email.substring(at);
    }

    /** Returns the first non-blank textual field among the supplied names. */
    private static String text(JsonNode node, String... names) {
        for (String name : names) {
            JsonNode value = node.get(name);
            if (value != null && value.isValueNode() && !value.isNull()) {
                String asText = value.asText();
                if (asText != null && !asText.isBlank()) {
                    return asText;
                }
            }
        }
        return null;
    }

    private static Integer intValue(JsonNode node, String... names) {
        for (String name : names) {
            JsonNode value = node.get(name);
            if (value != null && !value.isNull()) {
                if (value.isIntegralNumber()) {
                    return value.asInt();
                }
                if (value.isTextual()) {
                    try {
                        return Integer.parseInt(value.asText().trim());
                    } catch (NumberFormatException ex) {
                        throw validation(name + " must be an integer", name);
                    }
                }
                throw validation(name + " must be an integer", name);
            }
        }
        return null;
    }

    private static Double doubleValue(JsonNode node, String... names) {
        for (String name : names) {
            JsonNode value = node.get(name);
            if (value != null && !value.isNull()) {
                if (value.isNumber()) {
                    return value.asDouble();
                }
                if (value.isTextual()) {
                    try {
                        return Double.parseDouble(value.asText().trim());
                    } catch (NumberFormatException ex) {
                        throw validation(name + " must be a number", name);
                    }
                }
                throw validation(name + " must be a number", name);
            }
        }
        return null;
    }

    private static String capitalize(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        return value.charAt(0) + value.substring(1).toLowerCase(Locale.ROOT);
    }

    private static ApiException validation(String message, String field) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("field", field);
        detail.put("message", message);
        return ApiException.badRequest(ErrorCode.VALIDATION_ERROR, message, List.of(detail));
    }
}
