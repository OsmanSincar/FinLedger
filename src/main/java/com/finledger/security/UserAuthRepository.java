package com.finledger.security;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Reads user identities from the authoritative ledger.users table (never duplicates user storage).
 */
@Repository
public class UserAuthRepository {
    public record UserRecord(UUID id, String email, String passwordHash, String role, String status) {}

    private final JdbcTemplate jdbc;

    public UserAuthRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<UserRecord> findByEmailIgnoreCase(String normalizedEmail) {
        return jdbc.query("""
                SELECT id, email, password_hash, role, status
                FROM ledger.users
                WHERE lower(email) = ?
                """, (rs, row) -> new UserRecord(
                rs.getObject("id", UUID.class),
                rs.getString("email"),
                rs.getString("password_hash"),
                rs.getString("role"),
                rs.getString("status")
        ), normalizedEmail).stream().findFirst();
    }

    public Optional<FinancialRole> findActiveRole(UUID userId) {
        return jdbc.query("""
                SELECT role FROM ledger.users
                WHERE id = ? AND status = 'ACTIVE'
                """, (rs, row) -> rs.getString("role"), userId)
                .stream()
                .findFirst()
                .flatMap(FinancialRole::fromClaim);
    }

    public boolean usersTableExists() {
        Boolean exists = jdbc.queryForObject("SELECT to_regclass('ledger.users') IS NOT NULL", Boolean.class);
        return Boolean.TRUE.equals(exists);
    }

    public boolean ownsAccount(UUID userId, UUID accountId) {
        Boolean owns = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM ledger.accounts WHERE id = ? AND user_id = ?)",
                Boolean.class, accountId, userId);
        return Boolean.TRUE.equals(owns);
    }
}
