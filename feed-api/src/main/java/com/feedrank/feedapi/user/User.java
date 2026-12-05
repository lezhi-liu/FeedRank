package com.feedrank.feedapi.user;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** Row of the {@code users} table (V3). Written by offline/create_demo_users.py; read-only here. */
@Entity
@Table(name = "users")
public class User {

    @Id
    @Column(name = "user_id")
    private Long userId;

    @Column(name = "demo_token_sha256", nullable = false, unique = true, columnDefinition = "text")
    private String demoTokenSha256;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "token_issued_at", nullable = false)
    private Instant tokenIssuedAt;

    protected User() {
    }

    public Long getUserId() { return userId; }
    public String getDemoTokenSha256() { return demoTokenSha256; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getTokenIssuedAt() { return tokenIssuedAt; }
}
