package com.trading.api;

import com.trading.execution.AccountService;
import com.trading.execution.PlanService;
import com.trading.execution.PortfolioQuery;
import com.trading.execution.persistence.ExecutionMapper;
import com.trading.operations.OpsProperties;
import com.trading.operations.persistence.OpsMapper;
import com.trading.security.AuthController;
import com.trading.security.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PAPER 계좌 상태 조회와 계획 승인 (설계서 3장 승인 창, 10.2).
 * 모든 API는 비밀번호 + TOTP 로그인 세션이 필요하다 (SecurityConfig).
 * 승인은 2단계다: TOTP 재인증으로 승인 nonce를 받고(5분, 1회용, 사용자·계획·해시에 묶임),
 * 화면에 보인 content hash와 nonce를 함께 보내 승인한다 (설계서 14장). 승인자는 로그인 사용자다.
 */
@RestController
@RequestMapping("/api/paper")
@ConditionalOnProperty(name = "trading.mode", havingValue = "PAPER")
public class PaperController {

    public record NonceRequest(String contentHash, String totp) {}

    public record ApproveRequest(String contentHash, String nonce) {}

    public record TotpRequest(String totp) {}

    /** 화면에서 운영자가 풀 수 있는 정지 사유. 나머지는 원인이 해소되면 각 서비스가 스스로 푼다. */
    public static final Set<String> MANUALLY_CLEARABLE = Set.of("EXTERNAL_ORDER", "DRAWDOWN_HALT", "PRE_OPEN_MISSED");

    private final OpsProperties props;
    private final AccountService accounts;
    private final PortfolioQuery portfolio;
    private final PlanService plans;
    private final ExecutionMapper db;
    private final OpsMapper ops;
    private final AuthService auth;

    public PaperController(OpsProperties props, AccountService accounts, PortfolioQuery portfolio, PlanService plans,
                           ExecutionMapper db, OpsMapper ops, AuthService auth) {
        this.auth = auth;
        this.props = props;
        this.accounts = accounts;
        this.portfolio = portfolio;
        this.plans = plans;
        this.db = db;
        this.ops = ops;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        String id = props.accountId();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("account", accounts.get(id));
        m.put("halts", db.haltRows(id));
        m.put("cash", portfolio.cash(id));
        m.put("positions", portfolio.positions(id));
        m.put("nav", db.recentNav(id, 30));
        m.put("jobs", ops.recentRuns(id, 20));
        return m;
    }

    @GetMapping("/plans")
    public List<Map<String, Object>> plans() {
        return db.recentPlans(props.accountId(), 20);
    }

    @GetMapping("/plans/{id}/items")
    public List<Map<String, Object>> items(@PathVariable UUID id) {
        return db.planItemRows(id);
    }

    @GetMapping("/orders")
    public List<Map<String, Object>> orders() {
        return db.recentOrders(props.accountId(), 100);
    }

    @PostMapping("/plans/{id}/approval-nonce")
    public ResponseEntity<Map<String, Object>> nonce(@PathVariable UUID id, @RequestBody NonceRequest req, HttpServletRequest http) {
        String user = AuthController.currentUser();
        if (!auth.verifyTotp(user, req.totp(), http.getRemoteAddr(), "APPROVAL_NONCE")) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "invalid code"));
        }
        String nonce = plans.issueApprovalNonce(id, req.contentHash(), user);
        return ResponseEntity.ok(Map.of("nonce", nonce, "ttlSeconds", PlanService.NONCE_TTL.toSeconds()));
    }

    @PostMapping("/plans/{id}/approve")
    public Map<String, Object> approve(@PathVariable UUID id, @RequestBody ApproveRequest req) {
        String user = AuthController.currentUser();
        plans.approveWithNonce(id, req.contentHash(), user, req.nonce());
        auth.record(user, "PLAN_APPROVED", id.toString(), Map.of("contentHash", req.contentHash()));
        return Map.of("planId", id, "status", "APPROVED");
    }

    @PostMapping("/plans/{id}/reject")
    public Map<String, Object> reject(@PathVariable UUID id) {
        String user = AuthController.currentUser();
        plans.reject(id, user);
        auth.record(user, "PLAN_REJECTED", id.toString(), Map.of());
        return Map.of("planId", id, "status", "REJECTED");
    }

    @PostMapping("/halts/{reason}/clear")
    public ResponseEntity<Map<String, Object>> clearHalt(@PathVariable String reason, @RequestBody TotpRequest req,
                                                         HttpServletRequest http) {
        String user = AuthController.currentUser();
        if (!MANUALLY_CLEARABLE.contains(reason)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", "halt " + reason + " clears automatically when its cause is resolved"));
        }
        if (!auth.verifyTotp(user, req.totp(), http.getRemoteAddr(), "CLEAR_HALT")) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "invalid code"));
        }
        accounts.clearHalt(props.accountId(), reason, "user:" + user);
        auth.record(user, "HALT_CLEARED", reason, Map.of("accountId", props.accountId()));
        return ResponseEntity.ok(Map.of("cleared", reason));
    }
}
