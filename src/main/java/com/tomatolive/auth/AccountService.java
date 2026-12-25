package com.tomatolive.auth;

import com.tomatolive.common.ApiException;
import com.tomatolive.common.CurrentUser;
import com.tomatolive.common.ErrorCode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Account lifecycle: registration, profile creation, login and JWT issuance.
 * All writes for one actor happen in a single database transaction.
 */
@Service
public class AccountService {

    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final double DEFAULT_RESTAURANT_LAT = 12.9716;
    private static final double DEFAULT_RESTAURANT_LNG = 77.5946;
    private static final String DEFAULT_RESTAURANT_ADDRESS = "12 Tomato Lane, Bengaluru";

    private static final RowMapper<UserAccount> USER_MAPPER = (rs, rowNum) -> new UserAccount(
            rs.getObject("id", UUID.class),
            rs.getString("email"),
            rs.getString("password_hash"),
            rs.getString("full_name"),
            UserRole.valueOf(rs.getString("role")),
            rs.getBoolean("enabled")
    );

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AccountService(JdbcTemplate jdbc, PasswordEncoder passwordEncoder, JwtService jwtService) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    /** Public registration: customers, restaurants and riders only. */
    @Transactional
    public ActorResponse register(RegisterRequest request) {
        if (request.role() == UserRole.ADMIN) {
            throw ApiException.forbidden("ADMIN accounts cannot be self-registered");
        }
        String email = normalizeEmail(request.email());
        if (findByEmail(email).isPresent()) {
            throw ApiException.conflict(ErrorCode.EMAIL_ALREADY_REGISTERED,
                    "An account with this email already exists", null);
        }
        try {
            UserAccount account = createAccount(
                    request.role(), email, request.password(), request.fullName().trim(),
                    request.capacity(), request.vehicleType(), request.restaurantName(),
                    request.address(), request.lat(), request.lng());
            return issueFor(account);
        } catch (DuplicateKeyException ex) {
            // Handles the race where two registrations pass the pre-check together.
            throw ApiException.conflict(ErrorCode.EMAIL_ALREADY_REGISTERED,
                    "An account with this email already exists", null);
        }
    }

    /** Email/password login. Failures are deliberately indistinguishable. */
    public ActorResponse login(LoginRequest request) {
        String email = normalizeEmail(request.email());
        UserAccount account = findByEmail(email)
                .filter(UserAccount::enabled)
                .filter(candidate -> passwordEncoder.matches(request.password(), candidate.passwordHash()))
                .orElseThrow(() -> ApiException.unauthorized(ErrorCode.INVALID_CREDENTIALS, "Invalid email or password"));
        return issueFor(account);
    }

    /** Returns a fresh token and current profile for the authenticated actor. */
    public ActorResponse me(CurrentUser principal) {
        UserAccount account = findById(principal.id())
                .filter(UserAccount::enabled)
                .orElseThrow(() -> ApiException.unauthorized(ErrorCode.UNAUTHORIZED, "Account no longer exists"));
        return issueFor(account);
    }

    /**
     * Idempotent actor provisioning used by the demo seeder and the gated eval hook.
     * If the email already exists, its existing account is returned (never duplicated).
     */
    @Transactional
    public ActorResponse ensureActor(UserRole role, String email, String rawPassword, String fullName,
                                     Integer capacity, String vehicleType, String restaurantName,
                                     String address, Double lat, Double lng) {
        String normalized = normalizeEmail(email);
        Optional<UserAccount> existing = findByEmail(normalized);
        if (existing.isPresent()) {
            return issueFor(existing.get());
        }
        try {
            UserAccount account = createAccount(role, normalized, rawPassword, fullName, capacity,
                    vehicleType, restaurantName, address, lat, lng);
            return issueFor(account);
        } catch (DuplicateKeyException ex) {
            UserAccount raced = findByEmail(normalized)
                    .orElseThrow(() -> ApiException.conflict(ErrorCode.DATA_CONFLICT,
                            "Account could not be provisioned", null));
            return issueFor(raced);
        }
    }

    public Optional<UserAccount> findByEmail(String email) {
        List<UserAccount> rows = jdbc.query(
                "SELECT id, email, password_hash, full_name, role, enabled FROM users WHERE lower(email) = lower(?)",
                USER_MAPPER, normalizeEmail(email));
        return rows.stream().findFirst();
    }

    public Optional<UserAccount> findById(UUID id) {
        List<UserAccount> rows = jdbc.query(
                "SELECT id, email, password_hash, full_name, role, enabled FROM users WHERE id = ?",
                USER_MAPPER, id);
        return rows.stream().findFirst();
    }

    /**
     * Creates users + the matching domain profile. Callers must hold a transaction
     * (register / ensureActor are @Transactional; self-invocation stays inside that proxy).
     */
    private UserAccount createAccount(UserRole role, String email, String rawPassword, String fullName,
                                      Integer capacity, String vehicleType, String restaurantName,
                                      String address, Double lat, Double lng) {
        if (rawPassword == null || rawPassword.length() < 8 || rawPassword.length() > 72) {
            throw ApiException.badRequest(ErrorCode.VALIDATION_ERROR, "password must be between 8 and 72 characters", null);
        }
        if (fullName == null || fullName.isBlank()) {
            throw ApiException.badRequest(ErrorCode.VALIDATION_ERROR, "full_name is required", null);
        }
        if (!EMAIL_PATTERN.matcher(email).matches()) {
            throw ApiException.badRequest(ErrorCode.VALIDATION_ERROR, "email must be a valid address", null);
        }

        UUID id = UUID.randomUUID();
        String hash = passwordEncoder.encode(rawPassword);
        jdbc.update("""
                INSERT INTO users (id, email, password_hash, full_name, role)
                VALUES (?, ?, ?, ?, CAST(? AS user_role))
                """, id, email, hash, fullName, role.name());

        switch (role) {
            case CUSTOMER -> jdbc.update(
                    "INSERT INTO customer_profiles (user_id) VALUES (?)", id);
            case RESTAURANT -> {
                String name = (restaurantName == null || restaurantName.isBlank())
                        ? fullName + "'s Kitchen" : restaurantName.trim();
                String resolvedAddress = (address == null || address.isBlank())
                        ? DEFAULT_RESTAURANT_ADDRESS : address.trim();
                double resolvedLat = validLat(lat) ? lat : DEFAULT_RESTAURANT_LAT;
                double resolvedLng = validLng(lng) ? lng : DEFAULT_RESTAURANT_LNG;
                jdbc.update("""
                        INSERT INTO restaurant_profiles (user_id, name, address, lat, lng)
                        VALUES (?, ?, ?, ?, ?)
                        """, id, name, resolvedAddress, resolvedLat, resolvedLng);
            }
            case RIDER -> {
                int resolvedCapacity = capacity == null ? 3 : capacity;
                if (resolvedCapacity < 1 || resolvedCapacity > 100) {
                    throw ApiException.badRequest(ErrorCode.VALIDATION_ERROR,
                            "capacity must be between 1 and 100", null);
                }
                String vehicle = (vehicleType == null || vehicleType.isBlank())
                        ? "BIKE" : vehicleType.trim().toUpperCase(Locale.ROOT);
                jdbc.update("""
                        INSERT INTO riders (user_id, capacity, vehicle_type)
                        VALUES (?, ?, ?)
                        """, id, resolvedCapacity, vehicle);
            }
            case ADMIN -> {
                // Administrators have no role-specific profile row.
            }
        }
        return new UserAccount(id, email, hash, fullName, role, true);
    }

    /** Builds the actor response, loading role-specific attributes from the database. */
    public ActorResponse issueFor(UserAccount account) {
        JwtService.IssuedToken issued = jwtService.issue(account);
        Integer capacity = null;
        String vehicleType = null;
        String restaurantName = null;

        switch (account.role()) {
            case RIDER -> {
                List<java.util.Map<String, Object>> rows = jdbc.queryForList(
                        "SELECT capacity, vehicle_type FROM riders WHERE user_id = ?", account.id());
                if (!rows.isEmpty()) {
                    capacity = ((Number) rows.getFirst().get("capacity")).intValue();
                    vehicleType = (String) rows.getFirst().get("vehicle_type");
                }
            }
            case RESTAURANT -> {
                List<String> names = jdbc.queryForList(
                        "SELECT name FROM restaurant_profiles WHERE user_id = ?", String.class, account.id());
                restaurantName = names.stream().findFirst().orElse(null);
            }
            default -> {
                // No extra attributes.
            }
        }

        UUID customerId = account.role() == UserRole.CUSTOMER ? account.id() : null;
        UUID restaurantId = account.role() == UserRole.RESTAURANT ? account.id() : null;
        UUID riderId = account.role() == UserRole.RIDER ? account.id() : null;

        return new ActorResponse(
                account.id(), account.id(), account.id(), account.email(), account.fullName(),
                account.role().name(), issued.token(), issued.token(), "Bearer",
                jwtService.getTtlSeconds(), issued.expiresAt(), capacity, vehicleType,
                restaurantName, customerId, restaurantId, riderId);
    }

    private static boolean validLat(Double value) {
        return value != null && value >= -90 && value <= 90;
    }

    private static boolean validLng(Double value) {
        return value != null && value >= -180 && value <= 180;
    }

    private static String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }
}
