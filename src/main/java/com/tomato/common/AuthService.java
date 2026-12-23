package com.tomato.common;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.UUID;

@Service
public class AuthService {

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final IdGenerator ids;
    private final String dummyHash;

    public AuthService(JdbcTemplate jdbc, PasswordEncoder passwordEncoder, JwtService jwtService, IdGenerator ids) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.ids = ids;
        this.dummyHash = passwordEncoder.encode("timing-equalization-dummy-value");
    }

    @Transactional
    public AuthResult signup(String rawEmail, String password, String name, Role role, Double lat, Double lng) {
        if (role == Role.ADMIN) {
            throw new TomatoException(ErrorCode.FORBIDDEN, "Cannot self-register as admin");
        }
        if (role == Role.RESTAURANT) {
            double rLat = lat != null ? lat : 19.0760;
            double rLng = lng != null ? lng : 72.8777;
            if (!Double.isFinite(rLat) || rLat < -90.0 || rLat > 90.0) {
                throw new TomatoException(ErrorCode.VALIDATION_FAILED, "lat must be between -90 and 90");
            }
            if (!Double.isFinite(rLng) || rLng < -180.0 || rLng > 180.0) {
                throw new TomatoException(ErrorCode.VALIDATION_FAILED, "lng must be between -180 and 180");
            }
        }

        String email = normalizeEmail(rawEmail);
        UUID id = ids.newId();
        String hash = passwordEncoder.encode(password);

        try {
            jdbc.update(
                    "INSERT INTO users (id, role, email, password_hash, name) VALUES (?, ?, ?, ?, ?)",
                    id, role.value(), email, hash, name
            );
        } catch (DuplicateKeyException ex) {
            throw new TomatoException(ErrorCode.EMAIL_ALREADY_EXISTS, "Email is already registered");
        }

        if (role == Role.RESTAURANT) {
            double rLat = lat != null ? lat : 19.0760;
            double rLng = lng != null ? lng : 72.8777;
            jdbc.update(
                    "INSERT INTO restaurants (id, name, lat, lng) VALUES (?, ?, ?, ?)",
                    id, name, rLat, rLng
            );
        } else if (role == Role.RIDER) {
            jdbc.update("INSERT INTO riders (id) VALUES (?)", id);
        }

        return new AuthResult(id, role, jwtService.mint(id, role));
    }

    public AuthResult login(String rawEmail, String password) {
        String email = normalizeEmail(rawEmail);
        var rows = jdbc.query(
                "SELECT id, role, password_hash FROM users WHERE email = ?",
                (rs, i) -> new UserRow(
                        rs.getObject("id", UUID.class),
                        Role.from(rs.getString("role")),
                        rs.getString("password_hash")
                ),
                email
        );
        if (rows.isEmpty()) {
            // Equalize BCrypt work factor to prevent email-existence timing oracle.
            passwordEncoder.matches(password, dummyHash);
            throw new TomatoException(ErrorCode.UNAUTHENTICATED, "Invalid email or password");
        }
        UserRow user = rows.getFirst();
        if (!passwordEncoder.matches(password, user.passwordHash())) {
            throw new TomatoException(ErrorCode.UNAUTHENTICATED, "Invalid email or password");
        }
        return new AuthResult(user.id(), user.role(), jwtService.mint(user.id(), user.role()));
    }

    private String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private record UserRow(UUID id, Role role, String passwordHash) {}

    public record AuthResult(UUID userId, Role role, String token) {}
}
