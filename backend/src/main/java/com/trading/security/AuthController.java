package com.trading.security;

import com.trading.common.TradingClock;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 로그인 2단계 (비밀번호 → TOTP)와 최초 사용자 설정.
 * 비밀번호만 통과한 세션은 5분 안에 TOTP를 넣어야 하며, 그 전에는 어떤 API도 쓸 수 없다.
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    public record Credentials(String username, String password) {}

    public record Code(String code) {}

    public record SetupRequest(String setupToken, String username, String password) {}

    static final String PENDING_USER = "auth.pending.user";
    static final String PENDING_AT = "auth.pending.at";
    static final String SETUP_USER = "auth.setup.user";
    static final Duration PENDING_TTL = Duration.ofMinutes(5);

    private final AuthService auth;
    private final LoginRateLimiter limiter;
    private final SecurityContextRepository contexts;
    private final TradingClock clock;
    private final String setupToken;

    public AuthController(AuthService auth, LoginRateLimiter limiter, SecurityContextRepository contexts, TradingClock clock,
                          @Value("${trading.security.setup-token:}") String setupToken) {
        this.setupToken = setupToken;
        this.auth = auth;
        this.limiter = limiter;
        this.contexts = contexts;
        this.clock = clock;
    }

    @GetMapping("/state")
    public Map<String, Object> state(HttpServletRequest req) {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        boolean authenticated = a instanceof UsernamePasswordAuthenticationToken && a.isAuthenticated();
        HttpSession s = req.getSession(false);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("setupRequired", auth.setupRequired());
        m.put("authenticated", authenticated);
        m.put("username", authenticated ? a.getName() : null);
        m.put("totpPending", !authenticated && s != null && pendingUser(s) != null);
        return m;
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> login(@RequestBody Credentials c, HttpServletRequest req) {
        String remote = req.getRemoteAddr();
        if (!limiter.tryAcquire(remote)) return status(HttpStatus.TOO_MANY_REQUESTS, "too many attempts");
        AuthService.PasswordResult r = auth.checkPassword(c.username(), c.password(), remote);
        if (r == AuthService.PasswordResult.LOCKED) return status(HttpStatus.LOCKED, "account locked, try later");
        if (r != AuthService.PasswordResult.OK) return status(HttpStatus.UNAUTHORIZED, "invalid credentials");
        HttpSession s = req.getSession(true);
        req.changeSessionId();
        s.setAttribute(PENDING_USER, c.username());
        s.setAttribute(PENDING_AT, clock.now());
        return ResponseEntity.ok(Map.of("next", "TOTP"));
    }

    @PostMapping("/totp")
    public ResponseEntity<Map<String, Object>> totp(@RequestBody Code c, HttpServletRequest req, HttpServletResponse res) {
        String remote = req.getRemoteAddr();
        if (!limiter.tryAcquire(remote)) return status(HttpStatus.TOO_MANY_REQUESTS, "too many attempts");
        HttpSession s = req.getSession(false);
        String user = s == null ? null : pendingUser(s);
        if (user == null) return status(HttpStatus.UNAUTHORIZED, "password step required");
        if (!auth.verifyTotp(user, c.code(), remote, "LOGIN")) return status(HttpStatus.UNAUTHORIZED, "invalid code");
        signIn(user, req, res);
        return ResponseEntity.ok(Map.of("username", user));
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletRequest req) {
        HttpSession s = req.getSession(false);
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a != null && a.isAuthenticated()) auth.record(a.getName(), "AUTH_LOGOUT", a.getName(), Map.of());
        if (s != null) s.invalidate();
        SecurityContextHolder.clearContext();
        return Map.of("ok", true);
    }

    /** 이 계정의 모든 세션 종료 (이 세션 포함). TOTP 재확인 필요. */
    @PostMapping("/revoke-sessions")
    public ResponseEntity<Map<String, Object>> revokeAll(@RequestBody Code c, HttpServletRequest req) {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !(a instanceof UsernamePasswordAuthenticationToken)) return status(HttpStatus.UNAUTHORIZED, "login required");
        if (!auth.verifyTotp(a.getName(), c.code(), req.getRemoteAddr(), "REVOKE_SESSIONS")) {
            return status(HttpStatus.FORBIDDEN, "invalid code");
        }
        auth.revokeAllSessions(a.getName());
        HttpSession s = req.getSession(false);
        if (s != null) s.invalidate();
        SecurityContextHolder.clearContext();
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @PostMapping("/setup")
    public ResponseEntity<Map<String, Object>> setup(@RequestBody SetupRequest c, HttpServletRequest req) {
        if (!limiter.tryAcquire(req.getRemoteAddr())) return status(HttpStatus.TOO_MANY_REQUESTS, "too many attempts");
        // 사용자가 아직 없을 때 같은 망의 다른 사람이 먼저 계정을 만들지 못하게, 서버 .env의 설정 토큰을 요구한다
        if (setupToken == null || setupToken.isBlank()) {
            return status(HttpStatus.SERVICE_UNAVAILABLE, "TRADING_SETUP_TOKEN is not configured on the server");
        }
        if (c.setupToken() == null || !java.security.MessageDigest.isEqual(
                setupToken.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                c.setupToken().getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            auth.record("anonymous", "AUTH_SETUP_TOKEN_FAILED", String.valueOf(c.username()), Map.of("remote", req.getRemoteAddr()));
            return status(HttpStatus.FORBIDDEN, "invalid setup token");
        }
        AuthService.SetupStart st = auth.startSetup(c.username(), c.password());
        HttpSession s = req.getSession(true);
        s.setAttribute(SETUP_USER, st.username());
        return ResponseEntity.ok(Map.of("username", st.username(), "secret", st.secret(), "otpauthUri", st.otpauthUri()));
    }

    @PostMapping("/setup/confirm")
    public ResponseEntity<Map<String, Object>> confirm(@RequestBody Code c, HttpServletRequest req, HttpServletResponse res) {
        if (!limiter.tryAcquire(req.getRemoteAddr())) return status(HttpStatus.TOO_MANY_REQUESTS, "too many attempts");
        HttpSession s = req.getSession(false);
        String user = s == null ? null : (String) s.getAttribute(SETUP_USER);
        if (user == null) return status(HttpStatus.BAD_REQUEST, "setup not started in this session");
        if (!auth.confirmSetup(user, c.code())) return status(HttpStatus.UNAUTHORIZED, "invalid code");
        s.removeAttribute(SETUP_USER);
        signIn(user, req, res);
        return ResponseEntity.ok(Map.of("username", user));
    }

    private void signIn(String user, HttpServletRequest req, HttpServletResponse res) {
        HttpSession s = req.getSession(true);
        s.removeAttribute(PENDING_USER);
        s.removeAttribute(PENDING_AT);
        req.changeSessionId(); // 세션 고정 방지
        req.getSession().setAttribute(SecurityConfig.AUTH_AT, clock.now());
        SecurityContext ctx = SecurityContextHolder.createEmptyContext();
        ctx.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(user, null,
                List.of(new SimpleGrantedAuthority("ROLE_OPERATOR"))));
        SecurityContextHolder.setContext(ctx);
        contexts.saveContext(ctx, req, res);
    }

    private String pendingUser(HttpSession s) {
        String u = (String) s.getAttribute(PENDING_USER);
        Instant at = (Instant) s.getAttribute(PENDING_AT);
        if (u == null || at == null || !clock.now().isBefore(at.plus(PENDING_TTL))) return null;
        return u;
    }

    private static ResponseEntity<Map<String, Object>> status(HttpStatus st, String msg) {
        return ResponseEntity.status(st).body(Map.of("error", msg));
    }

    /** 현재 로그인 사용자 (재인증 API에서 사용). */
    public static String currentUser() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (!(a instanceof UsernamePasswordAuthenticationToken) || !a.isAuthenticated()) {
            throw new IllegalStateException("login required");
        }
        return a.getName();
    }
}
