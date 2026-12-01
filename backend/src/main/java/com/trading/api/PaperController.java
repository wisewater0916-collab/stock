package com.trading.api;

import com.trading.execution.AccountService;
import com.trading.execution.PlanService;
import com.trading.execution.PortfolioQuery;
import com.trading.execution.persistence.ExecutionMapper;
import com.trading.operations.OpsProperties;
import com.trading.operations.persistence.OpsMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PAPER 계좌 상태 조회와 계획 승인 (설계서 3장 승인 창, 10.2).
 * 승인은 화면에 보인 content hash를 함께 보내야 한다. 인증(비밀번호+TOTP)은 승인 화면과 함께 다음 단계에서 붙이며,
 * 그 전까지 API는 127.0.0.1에만 열린다 (ADR 0001 #18).
 */
@RestController
@RequestMapping("/api/paper")
@ConditionalOnProperty(name = "trading.mode", havingValue = "PAPER")
public class PaperController {

    public record ApproveRequest(String contentHash, String approver) {}

    private final OpsProperties props;
    private final AccountService accounts;
    private final PortfolioQuery portfolio;
    private final PlanService plans;
    private final ExecutionMapper db;
    private final OpsMapper ops;

    public PaperController(OpsProperties props, AccountService accounts, PortfolioQuery portfolio, PlanService plans,
                           ExecutionMapper db, OpsMapper ops) {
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

    @PostMapping("/plans/{id}/approve")
    public Map<String, Object> approve(@PathVariable UUID id, @RequestBody ApproveRequest req) {
        plans.approve(id, req.contentHash(), req.approver() == null ? "user" : req.approver());
        return Map.of("planId", id, "status", "APPROVED");
    }

    @PostMapping("/plans/{id}/reject")
    public Map<String, Object> reject(@PathVariable UUID id, @RequestBody(required = false) ApproveRequest req) {
        plans.reject(id, req == null || req.approver() == null ? "user" : req.approver());
        return Map.of("planId", id, "status", "REJECTED");
    }
}
