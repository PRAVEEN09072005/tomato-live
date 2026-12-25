package com.tomatolive.auth;

import com.tomatolive.common.CurrentUser;
import com.tomatolive.config.TomatoProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/** Issues and verifies stateless HMAC-SHA256 JWTs. */
@Service
public class JwtService {

    private final SecretKey key;
    private final long ttlSeconds;

    public JwtService(TomatoProperties properties) {
        byte[] secretBytes = properties.getJwt().getSecret().getBytes(StandardCharsets.UTF_8);
        if (secretBytes.length < 32) {
            throw new IllegalStateException("tomato.jwt.secret (JWT_SECRET) must be at least 32 bytes for HS256");
        }
        if (properties.getJwt().getTtlSeconds() <= 0) {
            throw new IllegalStateException("tomato.jwt.ttl-seconds must be positive");
        }
        this.key = Keys.hmacShaKeyFor(secretBytes);
        this.ttlSeconds = properties.getJwt().getTtlSeconds();
    }

    public IssuedToken issue(UserAccount user) {
        Instant issuedAt = Instant.now();
        Instant expiresAt = issuedAt.plusSeconds(ttlSeconds);
        String token = Jwts.builder()
                .subject(user.id().toString())
                .claim("email", user.email())
                .claim("name", user.fullName())
                .claim("role", user.role().name())
                .issuedAt(Date.from(issuedAt))
                .expiration(Date.from(expiresAt))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
        return new IssuedToken(token, expiresAt);
    }

    /**
     * Verifies signature and expiry, returning the authenticated principal.
     *
     * @throws JwtException if the token is malformed, tampered with or expired
     */
    public CurrentUser parse(String token) {
        Claims claims = Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(token)
                .getPayload();
        UUID id = UUID.fromString(claims.getSubject());
        UserRole role = UserRole.valueOf(claims.get("role", String.class));
        return new CurrentUser(id, claims.get("email", String.class), claims.get("name", String.class), role);
    }

    public long getTtlSeconds() {
        return ttlSeconds;
    }

    public record IssuedToken(String token, Instant expiresAt) {
    }
}
