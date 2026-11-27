package com.example.backend.security;

import java.util.Date;
import javax.crypto.SecretKey;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class JwtUtil {

    private final SecretKey KEY;

    // Secret is now injected from environment variable JWT_SECRET
    // (falls back to application.properties key jwt.secret)
    // Generate a strong one: openssl rand -base64 64
    // How long a login stays valid. SECURITY: a login token is a "key" kept in the browser; the
    // shorter it lives, the less time a stolen copy is useful. Was a fixed 24 h; now 8 h by default
    // (one working day). Change it with the JWT_EXPIRATION_HOURS environment variable or
    // jwt.expiration-hours in application.properties. Kept between 1 and 72 hours.
    private final long expirationMillis;

    public JwtUtil(@Value("${jwt.secret}") String secret,
                   @Value("${jwt.expiration-hours:8}") long expirationHours) {
        if (secret == null || secret.length() < 32) {
            throw new IllegalStateException(
                "jwt.secret must be at least 32 characters. " +
                "Set the JWT_SECRET environment variable in production.");
        }
        this.KEY = Keys.hmacShaKeyFor(secret.getBytes());
        long hours = Math.max(1L, Math.min(72L, expirationHours));
        this.expirationMillis = hours * 60L * 60L * 1000L;
    }

    public String generateToken(String username) {
        return Jwts.builder()
                .subject(username)
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + expirationMillis))
                .signWith(KEY)
                .compact();
    }

    public String extractUsername(String token) {
        return getClaims(token).getSubject();
    }

    public boolean isTokenValid(String token) {
        try {
            getClaims(token);
            return true;
        } catch (JwtException | IllegalArgumentException e) {
            return false;
        }
    }

    private Claims getClaims(String token) {
        return Jwts.parser()
                .verifyWith(KEY)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }
}