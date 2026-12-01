package com.trading.security;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;

/** 운영자 계정 (JPA, ADR 0001 #26: 단순 CRUD 테이블). */
@Entity
@Table(name = "tb_app_user")
public class AppUser {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "user_id")
    private Long id;

    @Column(nullable = false, unique = true)
    private String username;

    @Column(name = "password_hash", nullable = false)
    private String passwordHash;

    @Column(name = "totp_secret_enc", nullable = false)
    private String totpSecretEnc;

    @Column(name = "totp_enabled", nullable = false)
    private boolean totpEnabled;

    @Column(name = "last_totp_step", nullable = false)
    private long lastTotpStep;

    @Column(name = "failed_attempts", nullable = false)
    private int failedAttempts;

    @Column(name = "locked_until")
    private Instant lockedUntil;

    @Column(name = "sessions_valid_after", nullable = false)
    private Instant sessionsValidAfter;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Version
    private long version;

    protected AppUser() {}

    public AppUser(String username, String passwordHash, String totpSecretEnc, Instant now) {
        this.username = username;
        this.passwordHash = passwordHash;
        this.totpSecretEnc = totpSecretEnc;
        this.sessionsValidAfter = now;
        this.createdAt = now;
    }

    public Long getId() { return id; }
    public String getUsername() { return username; }
    public String getPasswordHash() { return passwordHash; }
    public void setPasswordHash(String v) { passwordHash = v; }
    public String getTotpSecretEnc() { return totpSecretEnc; }
    public void setTotpSecretEnc(String v) { totpSecretEnc = v; }
    public boolean isTotpEnabled() { return totpEnabled; }
    public void setTotpEnabled(boolean v) { totpEnabled = v; }
    public long getLastTotpStep() { return lastTotpStep; }
    public void setLastTotpStep(long v) { lastTotpStep = v; }
    public int getFailedAttempts() { return failedAttempts; }
    public void setFailedAttempts(int v) { failedAttempts = v; }
    public Instant getLockedUntil() { return lockedUntil; }
    public void setLockedUntil(Instant v) { lockedUntil = v; }
    public Instant getSessionsValidAfter() { return sessionsValidAfter; }
    public void setSessionsValidAfter(Instant v) { sessionsValidAfter = v; }
}
