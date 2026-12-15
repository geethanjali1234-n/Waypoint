package com.waypoint.security;

import com.waypoint.repository.UserRepository;
import org.springframework.beans.factory.annotation.Autowired;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;

/**
 * Generates signed JWT access tokens for authenticated users. The signing
 * secret is required to come from configuration (JWT_SECRET env var) and is
 * never hardcoded - a missing or too-short secret fails fast at startup via
 * the underlying JJWT key validation.
 */
@Component
public class JwtService {

    private final SecretKey signingKey;
    private final long expirationMs;

    private final UserRepository users;

    public JwtService(String secret, long expirationMs) {
        this(secret, expirationMs, null);
    }

    @Autowired
    public JwtService(
            @Value("${jwt.secret}") String secret,
            @Value("${jwt.expiration-ms}") long expirationMs, UserRepository users) {
        this.users = users;
        this.signingKey = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.expirationMs = expirationMs;
    }

    public String generateToken(String userId, String email, String role) {
        return generateToken(userId, email, role, null);
    }

    public String generateToken(String userId, String email, String role, String welcomeVersion) {
        Date now = new Date();
        Date expiry = new Date(now.getTime() + expirationMs);

        return Jwts.builder()
                .subject(userId)
                .claim("email", email)
                .claim("role", role)
                .claim("welcomeVersion", welcomeVersion)
                .issuedAt(now)
                .expiration(expiry)
                .signWith(signingKey)
                .compact();
    }

    /**
     * Parses and verifies a JWT's signature and expiry. Throws
     * {@link io.jsonwebtoken.JwtException} (or a subtype) if the token is
     * malformed, expired, or signed with a different key.
     */
    public Claims parseToken(String token) {
        return Jwts.parser()
                .verifyWith(signingKey)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    public String extractUserId(String token) {
        Claims claims = parseToken(token);
        String role = claims.get("role", String.class);
        if (users != null && ("EMPLOYEE".equals(role) || "HR".equals(role))) {
            var user = users.findById(claims.getSubject())
                    .orElseThrow(() -> new io.jsonwebtoken.JwtException("Account unavailable"));
            if (!java.util.Objects.equals(user.getWelcomeVersion(), claims.get("welcomeVersion", String.class))) {
                throw new io.jsonwebtoken.JwtException("Sign-in details replaced");
            }
        }
        return claims.getSubject();
    }

    public String extractRole(String token) {
        return parseToken(token).get("role", String.class);
    }
}
