package com.trading.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.common.Hashing;
import com.trading.common.TradingClock;
import com.trading.execution.AccountService;
import com.trading.execution.persistence.ExecutionMapper;
import com.trading.security.AppUserRepository;
import com.trading.security.LoginRateLimiter;
import com.trading.security.Totp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 로그인(비밀번호 + TOTP), 세션, CSRF, 승인 nonce (설계서 14장, 17장).
 * 실제 Spring Security 필터 체인과 PostgreSQL을 거친다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
class SecurityIntegrationTest {

    static final AtomicReference<Instant> NOW = new AtomicReference<>(Instant.parse("2024-06-03T10:00:00Z"));
    static final String ACCOUNT = "SEC-" + UUID.randomUUID().toString().substring(0, 8);
    static final String PASSWORD = "correct horse battery";

    @TestConfiguration
    static class ClockConfig {
        @Bean
        @Primary
        TradingClock testClock() {
            return NOW::get;
        }
    }

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> System.getenv("TEST_DB_URL"));
        r.add("spring.datasource.username", () -> System.getenv().getOrDefault("TEST_DB_USER", "trading"));
        r.add("spring.datasource.password", () -> System.getenv().getOrDefault("TEST_DB_PASSWORD", "trading"));
        r.add("spring.main.allow-bean-definition-overriding", () -> "true");
        r.add("trading.mode", () -> "PAPER");
        r.add("trading.ops.account-id", () -> ACCOUNT);
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AppUserRepository users;
    @Autowired LoginRateLimiter limiter;
    @Autowired AccountService accounts;
    @Autowired ExecutionMapper db;

    String secret;
    /** 화면과 같은 방식의 CSRF: XSRF-TOKEN 쿠키를 받아 X-XSRF-TOKEN 헤더로 돌려준다 (테스트용 csrf() 대체 없이 실제 저장소를 거친다). */
    jakarta.servlet.http.Cookie xsrf;

    @BeforeEach
    void setUp() throws Exception {
        NOW.set(NOW.get().plus(Duration.ofHours(1)));
        users.deleteAll();
        limiter.reset();
        if (!exists(ACCOUNT)) accounts.createPaperAccount(ACCOUNT, new BigDecimal("10000"));
        xsrf = mvc.perform(get("/api/auth/state")).andReturn().getResponse().getCookie("XSRF-TOKEN");
        assertThat(xsrf).isNotNull();
    }

    boolean exists(String id) {
        try {
            accounts.get(id);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // --- helpers ---

    ResultActions postJson(String url, MockHttpSession s, Object body) throws Exception {
        return mvc.perform(post(url).session(s).cookie(xsrf).header("X-XSRF-TOKEN", xsrf.getValue()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    JsonNode body(ResultActions r) throws Exception {
        MvcResult m = r.andReturn();
        return json.readTree(m.getResponse().getContentAsString());
    }

    String code() {
        return Totp.code(secret, Totp.step(NOW.get()));
    }

    /** 다음 30초 구간으로 시계를 옮긴다 (같은 TOTP 코드는 다시 쓸 수 없다). */
    void nextStep() {
        NOW.set(NOW.get().plusSeconds(Totp.STEP_SECONDS));
    }

    /** 최초 설정 → 등록 확인까지 끝낸 로그인 세션. */
    MockHttpSession setupAndLogin() throws Exception {
        MockHttpSession s = new MockHttpSession();
        JsonNode st = body(postJson("/api/auth/setup", s,
                Map.of("setupToken", "test-setup-token", "username", "operator", "password", PASSWORD)).andExpect(status().isOk()));
        secret = st.get("secret").asText();
        assertThat(st.get("otpauthUri").asText()).startsWith("otpauth://totp/");
        postJson("/api/auth/setup/confirm", s, Map.of("code", code())).andExpect(status().isOk());
        return s;
    }

    MockHttpSession login() throws Exception {
        nextStep();
        MockHttpSession s = new MockHttpSession();
        postJson("/api/auth/login", s, Map.of("username", "operator", "password", PASSWORD)).andExpect(status().isOk());
        postJson("/api/auth/totp", s, Map.of("code", code())).andExpect(status().isOk());
        return s;
    }

    UUID readyPlan() {
        UUID id = UUID.randomUUID();
        String content = "{\"test\":\"" + id + "\"}";
        LocalDate session = LocalDate.of(2030, 1, 2 + (int) (Math.abs(id.getLeastSignificantBits()) % 20));
        db.insertPlan(id, ACCOUNT, session, db.nextPlanRevision(ACCOUNT, session), "STUB@1", "P@1",
                Timestamp.from(NOW.get()), Hashing.sha256(content), content, Timestamp.from(NOW.get().plus(Duration.ofHours(6))));
        return id;
    }

    String hash(UUID plan) {
        return db.recentPlans(ACCOUNT, 100).stream().filter(p -> plan.equals(p.get("plan_id")))
                .map(p -> (String) p.get("content_hash")).findFirst().orElseThrow();
    }

    // --- tests ---

    @Test
    void apiRequiresLogin() throws Exception {
        mvc.perform(get("/api/paper/status")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/backtests")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
        JsonNode st = json.readTree(mvc.perform(get("/api/auth/state")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertThat(st.get("setupRequired").asBoolean()).isTrue();
        assertThat(st.get("authenticated").asBoolean()).isFalse();
    }

    @Test
    void spaReceivesCsrfCookieAndHardenedHeaders() throws Exception {
        MvcResult r = mvc.perform(get("/api/auth/state")).andExpect(status().isOk()).andReturn();
        jakarta.servlet.http.Cookie xsrf = r.getResponse().getCookie("XSRF-TOKEN");
        assertThat(xsrf).isNotNull();
        assertThat(xsrf.isHttpOnly()).isFalse();
        assertThat(r.getResponse().getHeader("Content-Security-Policy")).contains("default-src 'self'");
        assertThat(r.getResponse().getHeader("X-Frame-Options")).isEqualTo("DENY");
        // 쿠키 값을 헤더로 돌려주면 로그인 요청이 CSRF를 통과한다 (화면이 하는 방식)
        mvc.perform(post("/api/auth/login").cookie(xsrf).header("X-XSRF-TOKEN", xsrf.getValue())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"nobody\",\"password\":\"x\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nobody\",\"password\":\"x\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void setupNeedsServerTokenAndClosesAfterwards() throws Exception {
        postJson("/api/auth/setup", new MockHttpSession(),
                Map.of("setupToken", "wrong", "username", "operator", "password", PASSWORD)).andExpect(status().isForbidden());
        postJson("/api/auth/setup", new MockHttpSession(),
                Map.of("setupToken", "test-setup-token", "username", "operator", "password", "short")).andExpect(status().isBadRequest());
        MockHttpSession s = setupAndLogin();
        mvc.perform(get("/api/paper/status").session(s)).andExpect(status().isOk());
        postJson("/api/auth/setup", new MockHttpSession(),
                Map.of("setupToken", "test-setup-token", "username", "intruder", "password", PASSWORD)).andExpect(status().isConflict());
    }

    @Test
    void passwordAloneIsNotEnough() throws Exception {
        setupAndLogin();
        nextStep();
        MockHttpSession s = new MockHttpSession();
        postJson("/api/auth/login", s, Map.of("username", "operator", "password", PASSWORD)).andExpect(status().isOk());
        mvc.perform(get("/api/paper/status").session(s)).andExpect(status().isUnauthorized());
        postJson("/api/auth/totp", s, Map.of("code", "000000".equals(code()) ? "111111" : "000000")).andExpect(status().isUnauthorized());
        // TOTP 단계는 5분 안에
        NOW.set(NOW.get().plus(Duration.ofMinutes(6)));
        postJson("/api/auth/totp", s, Map.of("code", code())).andExpect(status().isUnauthorized());
    }

    @Test
    void loginRotatesSessionAndRequiresCsrf() throws Exception {
        setupAndLogin();
        nextStep();
        MockHttpSession s = new MockHttpSession();
        String before = s.getId();
        postJson("/api/auth/login", s, Map.of("username", "operator", "password", PASSWORD)).andExpect(status().isOk());
        String afterPassword = s.getId();
        postJson("/api/auth/totp", s, Map.of("code", code())).andExpect(status().isOk());
        assertThat(s.getId()).isNotEqualTo(before).isNotEqualTo(afterPassword);
        mvc.perform(get("/api/paper/status").session(s)).andExpect(status().isOk());
        // CSRF 토큰 없는 POST, 쿠키와 다른 헤더 값은 거부
        mvc.perform(post("/api/paper/plans/" + UUID.randomUUID() + "/reject").session(s)).andExpect(status().isForbidden());
        mvc.perform(post("/api/paper/plans/" + UUID.randomUUID() + "/reject").session(s).cookie(xsrf)
                .header("X-XSRF-TOKEN", "forged")).andExpect(status().isForbidden());
    }

    @Test
    void totpCodeCannotBeReused() throws Exception {
        setupAndLogin();
        nextStep();
        MockHttpSession a = new MockHttpSession();
        postJson("/api/auth/login", a, Map.of("username", "operator", "password", PASSWORD)).andExpect(status().isOk());
        String c = code();
        postJson("/api/auth/totp", a, Map.of("code", c)).andExpect(status().isOk());
        MockHttpSession b = new MockHttpSession();
        postJson("/api/auth/login", b, Map.of("username", "operator", "password", PASSWORD)).andExpect(status().isOk());
        postJson("/api/auth/totp", b, Map.of("code", c)).andExpect(status().isUnauthorized());
    }

    @Test
    void fiveBadPasswordsLockTheAccount() throws Exception {
        setupAndLogin();
        for (int i = 0; i < 4; i++) {
            postJson("/api/auth/login", new MockHttpSession(), Map.of("username", "operator", "password", "wrong password!"))
                    .andExpect(status().isUnauthorized());
        }
        postJson("/api/auth/login", new MockHttpSession(), Map.of("username", "operator", "password", "wrong password!"))
                .andExpect(status().isLocked());
        // 잠금 중에는 맞는 비밀번호도 거부
        postJson("/api/auth/login", new MockHttpSession(), Map.of("username", "operator", "password", PASSWORD))
                .andExpect(status().isLocked());
        NOW.set(NOW.get().plus(Duration.ofMinutes(16)));
        login();
    }

    @Test
    void sessionsExpireAbsolutelyAndCanBeRevoked() throws Exception {
        MockHttpSession first = setupAndLogin();
        MockHttpSession second = login();
        nextStep();
        postJson("/api/auth/revoke-sessions", second, Map.of("code", code())).andExpect(status().isOk());
        mvc.perform(get("/api/paper/status").session(first)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/paper/status").session(second)).andExpect(status().isUnauthorized());

        MockHttpSession third = login();
        mvc.perform(get("/api/paper/status").session(third)).andExpect(status().isOk());
        NOW.set(NOW.get().plus(Duration.ofHours(12)));
        mvc.perform(get("/api/paper/status").session(third)).andExpect(status().isUnauthorized());
    }

    @Test
    void approvalNeedsFreshTotpNonceBoundToPlanAndHash() throws Exception {
        MockHttpSession s = setupAndLogin();
        UUID plan = readyPlan();
        String hash = hash(plan);

        // nonce 없이, 또는 지어낸 nonce로는 승인 불가
        postJson("/api/paper/plans/" + plan + "/approve", s, Map.of("contentHash", hash)).andExpect(status().isConflict());
        postJson("/api/paper/plans/" + plan + "/approve", s, Map.of("contentHash", hash, "nonce", "00".repeat(32)))
                .andExpect(status().isConflict());

        // 틀린 TOTP로는 nonce 발급 불가
        nextStep();
        postJson("/api/paper/plans/" + plan + "/approval-nonce", s, Map.of("contentHash", hash, "totp", "000000".equals(code()) ? "111111" : "000000"))
                .andExpect(status().isForbidden());
        // 다른 해시로는 nonce 발급 불가
        postJson("/api/paper/plans/" + plan + "/approval-nonce", s, Map.of("contentHash", "0".repeat(64), "totp", code()))
                .andExpect(status().isConflict());

        nextStep();
        String nonce = body(postJson("/api/paper/plans/" + plan + "/approval-nonce", s, Map.of("contentHash", hash, "totp", code()))
                .andExpect(status().isOk())).get("nonce").asText();
        // 다른 계획에는 쓸 수 없다
        UUID other = readyPlan();
        postJson("/api/paper/plans/" + other + "/approve", s, Map.of("contentHash", hash(other), "nonce", nonce))
                .andExpect(status().isConflict());
        // 만료 후에는 쓸 수 없다
        NOW.set(NOW.get().plus(Duration.ofMinutes(6)));
        postJson("/api/paper/plans/" + plan + "/approve", s, Map.of("contentHash", hash, "nonce", nonce))
                .andExpect(status().isConflict());

        nextStep();
        String fresh = body(postJson("/api/paper/plans/" + plan + "/approval-nonce", s, Map.of("contentHash", hash, "totp", code()))
                .andExpect(status().isOk())).get("nonce").asText();
        postJson("/api/paper/plans/" + plan + "/approve", s, Map.of("contentHash", hash, "nonce", fresh)).andExpect(status().isOk());
        assertThat(db.recentPlans(ACCOUNT, 100).stream().filter(p -> plan.equals(p.get("plan_id"))).findFirst().orElseThrow()
                .get("status")).isEqualTo("APPROVED");
        // 1회용
        postJson("/api/paper/plans/" + plan + "/approve", s, Map.of("contentHash", hash, "nonce", fresh)).andExpect(status().isConflict());
    }

    @Test
    void onlyOperatorClearableHaltsCanBeCleared() throws Exception {
        MockHttpSession s = setupAndLogin();
        accounts.haltEntries(ACCOUNT, "EXTERNAL_ORDER", "test");
        accounts.haltEntries(ACCOUNT, "PROTECTION_DEGRADED", "test");
        nextStep();
        postJson("/api/paper/halts/PROTECTION_DEGRADED/clear", s, Map.of("totp", code())).andExpect(status().isBadRequest());
        postJson("/api/paper/halts/EXTERNAL_ORDER/clear", s, Map.of("totp", code())).andExpect(status().isOk());
        AccountService.Account a = accounts.get(ACCOUNT);
        assertThat(a.haltedFor("EXTERNAL_ORDER")).isFalse();
        assertThat(a.haltedFor("PROTECTION_DEGRADED")).isTrue();
        accounts.clearHalt(ACCOUNT, "PROTECTION_DEGRADED", "test");
    }
}
