package com.myzhgjb.slamonitor.api;

import com.myzhgjb.slamonitor.approval.ApprovalGate;
import com.myzhgjb.slamonitor.approval.PendingApproval;
import com.myzhgjb.slamonitor.audit.AuditService;
import com.myzhgjb.slamonitor.domain.SlaItem;
import com.myzhgjb.slamonitor.engine.MonitorEngine;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SLA 监控工作台 REST 接口。
 */
@RestController
@RequestMapping("/api")
public class MonitorController {

    private final MonitorEngine engine;
    private final ApprovalGate approvalGate;
    private final AuditService audit;

    public MonitorController(MonitorEngine engine, ApprovalGate approvalGate, AuditService audit) {
        this.engine = engine;
        this.approvalGate = approvalGate;
        this.audit = audit;
    }

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard() {
        return engine.dashboard(Instant.now());
    }

    @GetMapping("/items")
    public List<Map<String, Object>> items() {
        return engine.views(Instant.now());
    }

    @GetMapping("/items/{id}")
    public Map<String, Object> item(@PathVariable String id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("item", engine.require(id).toView(Instant.now()));
        m.put("checkpoints", engine.checkpointsOf(id));
        m.put("audit", audit.viewEvents(id));
        return m;
    }

    public record CreateRequest(String customer, String tier, String metric, String owner,
                                Integer startedMinutesAgo, Integer progressPct) {
    }

    @PostMapping("/items")
    public Map<String, Object> create(@RequestBody CreateRequest req) {
        int ago = req.startedMinutesAgo() == null ? 0 : req.startedMinutesAgo();
        SlaItem item = engine.createItem(
                blank(req.customer()) ? "示例客户" : req.customer(),
                blank(req.tier()) ? "SILVER" : req.tier(),
                blank(req.metric()) ? "RESOLVE" : req.metric(),
                blank(req.owner()) ? "值班客服" : req.owner(),
                Instant.now().minus(Duration.ofMinutes(ago)),
                req.progressPct() == null ? 20 : req.progressPct());
        return Map.of("item", item.toView(Instant.now()));
    }

    @PostMapping("/scan")
    public Map<String, Object> scan() {
        return engine.scanBatch(Instant.now(), null);
    }

    @PostMapping("/items/{id}/met")
    public Map<String, Object> met(@PathVariable String id) {
        return Map.of("item", engine.markMet(id, "值班客服", Instant.now()).toView(Instant.now()));
    }

    public record ArchiveRequest(String reason, String note) {
    }

    @PostMapping("/items/{id}/archive")
    public Map<String, Object> archive(@PathVariable String id,
                                       @RequestBody(required = false) ArchiveRequest req) {
        String reason = req == null || req.reason() == null ? "OTHER" : req.reason();
        String note = req == null ? null : req.note();
        return Map.of("item", engine.archive(id, reason, note, "SLA 管理员", Instant.now())
                .toView(Instant.now()));
    }

    public record ExtensionRequest(Integer extraMinutes, String reason) {
    }

    @PostMapping("/items/{id}/extension")
    public Map<String, Object> extension(@PathVariable String id,
                                         @RequestBody(required = false) ExtensionRequest req) {
        int extra = req == null || req.extraMinutes() == null ? 30 : req.extraMinutes();
        String reason = req == null || req.reason() == null ? "客户环境复杂，申请延期" : req.reason();
        PendingApproval a = engine.requestExtension(id, extra, reason);
        return Map.of("approval", a.toView());
    }

    @PostMapping("/crash")
    public Map<String, Object> crash(@RequestParam(defaultValue = "2") int after) {
        return engine.simulateCrash(Instant.now(), after);
    }

    @PostMapping("/resume")
    public Map<String, Object> resume() {
        return engine.resumeBatch(Instant.now());
    }

    @GetMapping("/approvals")
    public List<Map<String, Object>> approvals() {
        return approvalGate.viewPending();
    }

    public record DecisionRequest(String operator, String comment) {
    }

    @PostMapping("/approvals/{id}/approve")
    public Map<String, Object> approve(@PathVariable String id,
                                       @RequestBody(required = false) DecisionRequest req) {
        String operator = req == null || req.operator() == null ? "SLA 主管" : req.operator();
        return engine.approveExtension(id, operator, req == null ? null : req.comment());
    }

    @PostMapping("/approvals/{id}/reject")
    public Map<String, Object> reject(@PathVariable String id,
                                      @RequestBody(required = false) DecisionRequest req) {
        String operator = req == null || req.operator() == null ? "SLA 主管" : req.operator();
        return engine.rejectExtension(id, operator, req == null ? "不符合延期条件" : req.comment());
    }

    /** 演示数据：当前 6 条不同阶段 + 历史 7 条已归档，用来画出趋势与达标率 */
    @PostMapping("/demo")
    public Map<String, Object> demo() {
        if (!engine.views(Instant.now()).isEmpty()) {
            return Map.of("ok", true, "message", "已有监控项，未重复生成");
        }
        Instant now = Instant.now();

        // 历史：先造违约并归档（会走完整催办阶梯）
        String[][] breachedPast = {
                {"远洋物流", "BRONZE", "RESPONSE", "王悦", "2", "DEPENDENCY"},
                {"蓝鲸零售", "SILVER", "RESOLVE", "林一", "1", "VOLUME"}
        };
        for (String[] row : breachedPast) {
            SlaItem item = engine.createItem(row[0], row[1], row[2], row[3],
                    now.minus(Duration.ofDays(Long.parseLong(row[4]))), 100);
            engine.scanBatch(now, null);
            engine.archive(item.getId(), row[5], "历史违约归档（演示）", "SLA 管理员", now);
        }

        // 历史：达标并归档
        String[][] metPast = {
                {"明德教育", "GOLD", "RESPONSE", "陈果", "6"},
                {"启明软件", "SILVER", "RESTORE", "周航", "5"},
                {"和合医疗", "BRONZE", "RESOLVE", "赵敏", "4"},
                {"云图数据", "GOLD", "RESOLVE", "陈果", "3"}
        };
        for (String[] row : metPast) {
            long daysAgo = Long.parseLong(row[4]);
            Instant started = now.minus(Duration.ofDays(daysAgo));
            SlaItem item = engine.createItem(row[0], row[1], row[2], row[3], started, 100);
            engine.markMet(item.getId(), row[3], started.plus(Duration.ofMinutes(10)));
            engine.archive(item.getId(), "OTHER", "达标归档（演示）", "SLA 管理员", now);
        }

        // 当前：6 条处于不同阶段
        SlaItem a1 = engine.createItem("星环科技", "GOLD", "RESPONSE", "陈果",
                now.minus(Duration.ofMinutes(10)), 60);
        SlaItem a2 = engine.createItem("云图数据", "SILVER", "RESOLVE", "林一",
                now.minus(Duration.ofMinutes(370)), 40);
        SlaItem a3 = engine.createItem("和合医疗", "BRONZE", "RESTORE", "赵敏",
                now.minus(Duration.ofMinutes(234)), 85);
        SlaItem a4 = engine.createItem("蓝鲸零售", "GOLD", "RESTORE", "周航",
                now.minus(Duration.ofMinutes(75)), 70);
        SlaItem a5 = engine.createItem("明德教育", "GOLD", "RESPONSE", "王悦",
                now.minus(Duration.ofMinutes(3)), 20);
        SlaItem a6 = engine.createItem("启明软件", "SILVER", "RESPONSE", "陈果",
                now.minus(Duration.ofMinutes(27)), 50);

        // 一次扫描把当前项推进到各自阶段
        engine.scanBatch(now, null);

        // 给一张高危项挂一个延期审批
        engine.requestExtension(a3.getId(), 60, "客户机房断电，恢复窗口需顺延");

        return Map.of("ok", true, "count", engine.views(now).size(),
                "message", "演示数据已生成");
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        engine.resetAll();
        return Map.of("ok", true, "message", "演示数据已重置");
    }

    @ExceptionHandler
    public ResponseEntity<Map<String, Object>> handle(Exception e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getClass().getSimpleName());
        body.put("message", e.getMessage());
        return ResponseEntity.badRequest().body(body);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
