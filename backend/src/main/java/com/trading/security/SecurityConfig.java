package com.trading.security;

import com.trading.common.TradingClock;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;

/**
 * 웹 보안 (설계서 17장).
 * <ul>
 *   <li>/api/auth/** 와 화면 정적 파일만 익명 허용. 나머지 API는 비밀번호 + TOTP를 모두 통과한 세션만.</li>
 *   <li>CSRF: XSRF-TOKEN 쿠키 → X-XSRF-TOKEN 헤더 (SPA 방식). 모든 POST에 필요.</li>
 *   <li>세션: 로그인 완료 시 세션 ID 교체(고정 방지), 유휴 30분(server.servlet.session.timeout), 절대 12시간,
 *       전체 세션 폐기 시각 이전에 만든 세션은 거부.</li>
 *   <li>쿠키: HttpOnly(세션), SameSite=Strict, Secure (COOKIE_SECURE=false는 로컬 개발만).</li>
 * </ul>
 */
@Configuration
public class SecurityConfig {

    public static final String AUTH_AT = "auth.at";
    public static final Duration ABSOLUTE_TIMEOUT = Duration.ofHours(12);

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    public SecretCipher secretCipher(@Value("${trading.security.secret-key:}") String key) {
        return new SecretCipher(key);
    }

    @Bean
    public SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http, SecurityContextRepository contexts, AuthService auth,
                                           TradingClock clock,
                                           @Value("${server.servlet.session.cookie.secure:true}") boolean secureCookie)
            throws Exception {
        CookieCsrfTokenRepository csrfRepo = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrfRepo.setCookieCustomizer(c -> c.sameSite("Strict").secure(secureCookie).path("/"));
        http
                .securityContext(s -> s.securityContextRepository(contexts))
                .csrf(c -> c.csrfTokenRepository(csrfRepo).csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler()))
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/api/auth/**", "/actuator/health").permitAll()
                        .requestMatchers("/api/**", "/actuator/**").authenticated()
                        .anyRequest().permitAll()) // 화면 정적 파일 (데이터는 모두 /api 뒤에 있다)
                .exceptionHandling(e -> e.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .formLogin(f -> f.disable())
                .httpBasic(b -> b.disable())
                .logout(l -> l.disable())
                .sessionManagement(s -> s.sessionFixation(f -> f.changeSessionId()))
                .headers(h -> h
                        .contentSecurityPolicy(c -> c.policyDirectives(
                                "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'"))
                        .referrerPolicy(r -> r.policy(
                                org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER)))
                .addFilterAfter(new CsrfCookieFilter(), CsrfFilter.class)
                .addFilterAfter(new SessionGuardFilter(auth, clock), SecurityContextHolderFilter.class);
        return http.build();
    }

    /** 지연 로딩되는 CSRF 토큰을 매 요청 읽어 XSRF-TOKEN 쿠키가 항상 내려가게 한다. */
    static final class CsrfCookieFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                throws ServletException, IOException {
            CsrfToken token = (CsrfToken) req.getAttribute(CsrfToken.class.getName());
            if (token != null) token.getToken();
            chain.doFilter(req, res);
        }
    }

    /** 절대 시간 초과와 전체 세션 폐기를 확인한다. 걸리면 세션을 끝내고 익명으로 처리한다. */
    static final class SessionGuardFilter extends OncePerRequestFilter {
        private final AuthService auth;
        private final TradingClock clock;

        SessionGuardFilter(AuthService auth, TradingClock clock) {
            this.auth = auth;
            this.clock = clock;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                throws ServletException, IOException {
            Authentication a = SecurityContextHolder.getContext().getAuthentication();
            HttpSession session = req.getSession(false);
            if (a != null && a.isAuthenticated() && session != null) {
                Instant at = (Instant) session.getAttribute(AUTH_AT);
                boolean expired = at == null || !clock.now().isBefore(at.plus(ABSOLUTE_TIMEOUT))
                        || !auth.sessionStillValid(a.getName(), at);
                if (expired) {
                    session.invalidate();
                    SecurityContextHolder.clearContext();
                }
            }
            chain.doFilter(req, res);
        }
    }
}
