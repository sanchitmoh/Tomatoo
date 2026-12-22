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

    public AuthService(JdbcTemplate jdbc, PasswordEncoder passwordEncoder, JwtService jwtService, IdGenerator ids) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.ids = ids;
    }

    @Transactional
    public AuthResult signup(String rawEmail, String password, String name, Role role, Double lat, Double lng) {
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
        if (rows.isEmpty() || !passwordEncoder.matches(password, rows.getFirst().passwordHash())) {
            throw new TomatoException(ErrorCode.UNAUTHENTICATED, "Invalid email or password");
        }
        UserRow user = rows.getFirst();
        return new AuthResult(user.id(), user.role(), jwtService.mint(user.id(), user.role()));
    }

    private String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private record UserRow(UUID id, Role role, String passwordHash) {}

    public record AuthResult(UUID userId, Role role, String token) {}
}
