package com.trading.security;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.common.TradingClock;
import com.trading.security.persistence.AuditMapper;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.OptionalLong;

/**
 * 운영자 인증 (설계서 17장): 비밀번호 + TOTP 필수, 실패 5회면 15분 잠금, 같은 TOTP 코드 재사용 금지,
 * 전체 세션 폐기. 최초 사용자 설정은 TOTP가 켜진 사용자가 하나도 없을 때만 열린다.
 */
@Service
public class AuthService {

    public static final int MAX_FAILURES = 5;
    public static final Duration LOCK_DURATION = Duration.ofMinutes(15);
    public static final int MIN_PASSWORD_LENGTH = 12;
    public static final String ISSUER = "AI Stock Trading";

    public enum PasswordResult { OK, BAD, LOCKED }

    public record SetupStart(String username, String secret, String otpauthUri) {}

    private final AppUserRepository users;
    private final PasswordEncoder encoder;
    private final SecretCipher cipher;
    private final TradingClock clock;
    private final AuditMapper audit;
    private final ObjectMapper json;
    private final String dummyHash;

    public AuthService(AppUserRepository users, PasswordEncoder encoder, SecretCipher cipher, TradingClock clock,
                       AuditMapper audit, ObjectMapper json) {
        this.users = users;
        this.encoder = encoder;
        this.cipher = cipher;
        this.clock = clock;
        this.audit = audit;
        this.json = json;
        this.dummyHash = encoder.encode("timing-equalizer-not-a-password");
    }

    public boolean setupRequired() {
        return !users.existsByTotpEnabledTrue();
    }

    @Transactional
    public SetupStart startSetup(String username, String password) {
        if (!setupRequired()) throw new IllegalStateException("setup is closed");
        if (username == null || !username.matches("[A-Za-z0-9._-]{3,32}")) {
            throw new IllegalArgumentException("username: 3-32 chars of letters, digits, . _ -");
        }
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("password must be at least " + MIN_PASSWORD_LENGTH + " characters");
        }
        // 끝내지 않은 이전 설정은 버린다 (TOTP가 켜진 사용자가 없을 때만 여기 온다)
        users.deleteAll(users.findAll().stream().filter(u -> !u.isTotpEnabled()).toList());
        users.flush();
        String secret = Totp.newSecret();
        users.save(new AppUser(username, encoder.encode(password), cipher.encrypt(secret), clock.now()));
        record("system", "AUTH_SETUP_STARTED", username, Map.of());
        return new SetupStart(username, secret, Totp.otpauthUri(ISSUER, username, secret));
    }

    @Transactional
    public boolean confirmSetup(String username, String code) {
        if (!setupRequired()) throw new IllegalStateException("setup is closed");
        AppUser u = users.findForUpdateByUsername(username).orElseThrow(() -> new IllegalStateException("no pending setup"));
        if (u.isTotpEnabled()) throw new IllegalStateException("already enabled");
        OptionalLong step = Totp.verify(cipher.decrypt(u.getTotpSecretEnc()), code, clock.now(), u.getLastTotpStep());
        if (step.isEmpty()) {
            record(username, "AUTH_SETUP_TOTP_FAILED", username, Map.of());
            return false;
        }
        u.setTotpEnabled(true);
        u.setLastTotpStep(step.getAsLong());
        u.setSessionsValidAfter(clock.now());
        record(username, "AUTH_SETUP_COMPLETED", username, Map.of());
        return true;
    }

    /** 1단계: 비밀번호. 성공해도 실패 횟수는 TOTP까지 통과해야 0이 된다. */
    @Transactional(noRollbackFor = RuntimeException.class)
    public PasswordResult checkPassword(String username, String password, String remote) {
        AppUser u = username == null ? null : users.findForUpdateByUsername(username).orElse(null);
        if (u == null || !u.isTotpEnabled()) {
            encoder.matches(password == null ? "" : password, dummyHash); // 존재 여부를 응답 시간으로 드러내지 않는다
            record(String.valueOf(username), "AUTH_PASSWORD_FAILED", String.valueOf(username), Map.of("remote", remote, "reason", "unknown"));
            return PasswordResult.BAD;
        }
        if (locked(u)) {
            record(username, "AUTH_LOCKED", username, Map.of("remote", remote));
            return PasswordResult.LOCKED;
        }
        if (!encoder.matches(password == null ? "" : password, u.getPasswordHash())) {
            fail(u, remote, "AUTH_PASSWORD_FAILED");
            return locked(u) ? PasswordResult.LOCKED : PasswordResult.BAD;
        }
        return PasswordResult.OK;
    }

    /** 2단계 또는 재인증: TOTP. 성공하면 실패 횟수를 0으로 되돌린다. */
    @Transactional(noRollbackFor = RuntimeException.class)
    public boolean verifyTotp(String username, String code, String remote, String purpose) {
        AppUser u = users.findForUpdateByUsername(username).orElse(null);
        if (u == null || !u.isTotpEnabled() || locked(u)) return false;
        OptionalLong step = Totp.verify(cipher.decrypt(u.getTotpSecretEnc()), code, clock.now(), u.getLastTotpStep());
        if (step.isEmpty()) {
            fail(u, remote, "AUTH_TOTP_FAILED");
            return false;
        }
        u.setLastTotpStep(step.getAsLong());
        u.setFailedAttempts(0);
        u.setLockedUntil(null);
        record(username, "AUTH_TOTP_OK", purpose, Map.of("remote", remote));
        return true;
    }

    /** 이 사용자의 모든 세션을 무효로 한다 (사고 대응 runbook). */
    @Transactional
    public void revokeAllSessions(String username) {
        AppUser u = users.findForUpdateByUsername(username).orElseThrow();
        u.setSessionsValidAfter(clock.now());
        record(username, "AUTH_SESSIONS_REVOKED", username, Map.of());
    }

    @Transactional(readOnly = true)
    public boolean sessionStillValid(String username, Instant authenticatedAt) {
        return users.findByUsername(username)
                .map(u -> u.isTotpEnabled() && !authenticatedAt.isBefore(u.getSessionsValidAfter()))
                .orElse(false);
    }

    public void record(String actor, String action, String target, Map<String, Object> detail) {
        try {
            audit.insert(actor, action, target, json.writeValueAsString(detail));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean locked(AppUser u) {
        return u.getLockedUntil() != null && clock.now().isBefore(u.getLockedUntil());
    }

    private void fail(AppUser u, String remote, String action) {
        int n = u.getFailedAttempts() + 1;
        u.setFailedAttempts(n);
        if (n >= MAX_FAILURES) {
            u.setLockedUntil(clock.now().plus(LOCK_DURATION));
            u.setFailedAttempts(0);
            record(u.getUsername(), "AUTH_LOCKED", u.getUsername(), Map.of("remote", remote));
        }
        record(u.getUsername(), action, u.getUsername(), Map.of("remote", remote, "failures", n));
    }
}
