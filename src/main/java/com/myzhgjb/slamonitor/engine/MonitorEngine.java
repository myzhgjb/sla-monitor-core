package com.myzhgjb.slamonitor.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.myzhgjb.slamonitor.approval.ApprovalGate;
import com.myzhgjb.slamonitor.approval.PendingApproval;
import com.myzhgjb.slamonitor.audit.AuditService;
import com.myzhgjb.slamonitor.checkpoint.Checkpoint;
import com.myzhgjb.slamonitor.checkpoint.CheckpointStore;
import com.myzhgjb.slamonitor.domain.Nudge;
import com.myzhgjb.slamonitor.domain.SlaItem;
import com.myzhgjb.slamonitor.domain.SlaPolicy;
import com.myzhgjb.slamonitor.idempotency.IdempotencyService;
import com.myzhgjb.slamonitor.statemachine.MonitorState;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SLA 监控引擎（批量长任务）。
 *
 * <p>扫描是"逐条推进 + 逐条落检查点"：1000 条监控项不是一次事务，
 * 崩在中途时，已经推进的条目不会重复催办，未推进的下次继续。</p>
 */
@Service
public class MonitorEngine {

    /** 催办阶梯：预警 30% → 提醒 20% → 升级 10% → 告警 3% → 违约 */
    private static final double STAGE_AT_RISK = 0.30;
    private static final double STAGE_REMIND = 0.20;
    private static final double STAGE_ESCALATE = 0.10;
    private static final double STAGE_ALERT = 0.03;

    private final Map<String, SlaItem> items = new ConcurrentHashMap<>();

    private final CheckpointStore checkpointStore;
    private final IdempotencyService idempotency;
    private final ApprovalGate approvalGate;
    private final AuditService audit;

    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    public MonitorEngine(CheckpointStore checkpointStore,
                         IdempotencyService idempotency,
                         ApprovalGate approvalGate,
                         AuditService audit) {
        this.checkpointStore = checkpointStore;
        this.idempotency = idempotency;
        this.approvalGate = approvalGate;
        this.audit = audit;
    }

    @PostConstruct
    public void recoverUnfinished() {
        for (String runId : checkpointStore.listRuns()) {
            Optional<Checkpoint> last = checkpointStore.loadLatest(runId);
            if (last.isEmpty()) {
                continue;
            }
            try {
                SlaItem item = mapper.readValue(last.get().payload(), SlaItem.class);
                if (!item.getState().isTerminal()) {
                    items.putIfAbsent(item.getId(), item);
                }
            } catch (Exception e) {
                System.err.println("[恢复] 检查点解析失败 run=" + runId + " : " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------ 创建 / 查询

    public SlaItem createItem(String customer, String tier, String metric, String owner,
                              Instant startedAt, int progressPct) {
        SlaPolicy.Tier t = SlaPolicy.Tier.of(tier);
        SlaPolicy.Metric m = SlaPolicy.Metric.of(metric);
        int threshold = SlaPolicy.thresholdMinutes(m, t);
        String id = "SLA-" + System.currentTimeMillis() % 1_000_000
                + "-" + (int) (Math.random() * 900 + 100);
        SlaItem item = new SlaItem(id, customer, t.name(), m.name(),
                owner == null ? "未指派" : owner, threshold, startedAt, progressPct);
        items.put(id, item);
        checkpoint(item, "create");
        audit.record(id, "create", "system", "create_item",
                "创建 " + t.getLabel() + " / " + m.getLabel() + " 监控项，阈值 " + threshold + " 分钟", 0, "ok");
        return item;
    }

    public SlaItem require(String id) {
        SlaItem item = items.get(id);
        if (item == null) {
            throw new IllegalArgumentException("监控项不存在: " + id);
        }
        return item;
    }

    public List<SlaItem> list() {
        return items.values().stream()
                .sorted(Comparator.comparing(SlaItem::getDueAt))
                .toList();
    }

    public List<Map<String, Object>> views(Instant now) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (SlaItem item : list()) {
            list.add(item.toView(now));
        }
        return list;
    }

    // ------------------------------------------------------------ 批量扫描

    /** 扫描全部未完结项；crashAfter 用于模拟批处理中途进程被强杀 */
    public Map<String, Object> scanBatch(Instant now, Integer crashAfter) {
        int scanned = 0;
        int transitions = 0;
        int nudged = 0;
        int breached = 0;
        int processed = 0;
        for (SlaItem item : list()) {
            if (!item.getState().isOpen()) {
                continue;
            }
            synchronized (item) {
                int before = item.getReminders().size();
                MonitorState from = item.getState();
                scanOne(item, now);
                scanned++;
                if (item.getState() != from) {
                    transitions++;
                }
                nudged += item.getReminders().size() - before;
                if (item.getState() == MonitorState.BREACHED) {
                    breached++;
                }
            }
            processed++;
            if (crashAfter != null && processed >= crashAfter) {
                // 模拟进程死亡：内存上下文全丢，只剩检查点
                items.clear();
                throw new CrashSimulatedException("模拟强杀：已处理 " + processed + " 条，内存上下文已丢弃");
            }
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("scanned", scanned);
        r.put("transitions", transitions);
        r.put("nudges", nudged);
        r.put("breached", breached);
        r.put("at", now.toString());
        return r;
    }

    private void scanOne(SlaItem item, Instant now) {
        // 首次被扫描到即视为"纳入监控"，哪怕剩余时间仍充裕
        if (item.getState() == MonitorState.CREATED) {
            item.moveTo(MonitorState.MONITORING);
            checkpoint(item, "scan_monitoring");
        }
        MonitorState target = targetState(item, now);
        while (rank(item.getState()) < rank(target)) {
            MonitorState next = byRank(rank(item.getState()) + 1);
            item.moveTo(next);
            if (next == MonitorState.REMINDED) {
                sendNudge(item, 1, now);
            } else if (next == MonitorState.ESCALATED) {
                sendNudge(item, 2, now);
            } else if (next == MonitorState.ALERTED) {
                sendNudge(item, 3, now);
            } else if (next == MonitorState.BREACHED) {
                item.setOutcome("BREACHED");
                item.setBreachedAt(now);
                audit.record(item.getId(), "breach", "system", "breach",
                        "已超出承诺时长 " + item.getThresholdMinutes() + " 分钟", 0, "breach");
            }
            checkpoint(item, "scan_" + next.name().toLowerCase());
        }
    }

    private MonitorState targetState(SlaItem item, Instant now) {
        long remaining = Duration.between(now, item.getDueAt()).getSeconds();
        if (remaining <= 0) {
            return MonitorState.BREACHED;
        }
        double ratio = item.remainingRatio(now);
        if (ratio <= STAGE_ALERT) {
            return MonitorState.ALERTED;
        }
        if (ratio <= STAGE_ESCALATE) {
            return MonitorState.ESCALATED;
        }
        if (ratio <= STAGE_REMIND) {
            return MonitorState.REMINDED;
        }
        if (ratio <= STAGE_AT_RISK) {
            return MonitorState.AT_RISK;
        }
        return MonitorState.MONITORING;
    }

    /**
     * 催办发送：幂等键 = 监控项 + 级别。
     * 同一级别无论扫描多少次，外部只发一条；历史 reminders 里也只保留一条。
     */
    private void sendNudge(SlaItem item, int level, Instant now) {
        String label = switch (level) {
            case 1 -> "提醒";
            case 2 -> "升级";
            default -> "告警";
        };
        for (Nudge n : item.getReminders()) {
            if (n.level() == level) {
                return;
            }
        }
        String key = idempotency.key("nudge:" + item.getId() + ":L" + level,
                item.getCustomer() + "#" + item.getMetric() + "#" + item.getTier());
        String receipt = idempotency.execute(key,
                () -> "MSG-" + label + "-" + item.getId(),
                x -> x, x -> x);
        item.getReminders().add(new Nudge(level, label, now.toString(),
                level == 3 ? "电话+IM" : "IM+邮件", key.substring(0, 10)));
        audit.record(item.getId(), "nudge", "agent", "nudge_L" + level,
                "发送" + label + "催办（剩余 " + Math.max(0, item.remainingSeconds(now) / 60)
                        + " 分钟，回执 " + receipt + "）", 0, "ok");
    }

    private static int rank(MonitorState s) {
        return switch (s) {
            case CREATED, MONITORING -> 1;
            case AT_RISK -> 2;
            case REMINDED -> 3;
            case ESCALATED -> 4;
            case ALERTED -> 5;
            case BREACHED -> 6;
            default -> 7;
        };
    }

    private static MonitorState byRank(int rank) {
        return switch (rank) {
            case 2 -> MonitorState.AT_RISK;
            case 3 -> MonitorState.REMINDED;
            case 4 -> MonitorState.ESCALATED;
            case 5 -> MonitorState.ALERTED;
            case 6 -> MonitorState.BREACHED;
            default -> MonitorState.MONITORING;
        };
    }

    // ------------------------------------------------------------ 完成 / 归档

    public SlaItem markMet(String id, String operator, Instant now) {
        SlaItem item = require(id);
        synchronized (item) {
            item.moveTo(MonitorState.MET);
            item.setMetAt(now);
            item.setOutcome("MET");
            checkpoint(item, "met");
            audit.record(id, "met", operator == null ? "客服" : operator, "met",
                    "在承诺时长内完成，剩余 " + Math.max(0, item.remainingSeconds(now) / 60) + " 分钟", 0, "ok");
            return item;
        }
    }

    /** 违约归档：必须给出原因分类，归档后不可再改 */
    public SlaItem archive(String id, String reason, String note, String operator, Instant now) {
        SlaItem item = require(id);
        synchronized (item) {
            if (item.getState() != MonitorState.BREACHED && item.getState() != MonitorState.MET) {
                throw new IllegalStateException("只有已违约或已达标的监控项才能归档，当前: "
                        + item.getState());
            }
            item.moveTo(MonitorState.ARCHIVED);
            item.setArchivedAt(now);
            item.setBreachReason(reason == null || reason.isBlank() ? "OTHER" : reason);
            item.setBreachNote(note);
            checkpoint(item, "archive");
            audit.record(id, "archive", operator == null ? "SLA 管理员" : operator, "archive",
                    "归档，原因分类 " + item.getBreachReason() + (note == null ? "" : "（" + note + "）"), 0, "ok");
            return item;
        }
    }

    // ------------------------------------------------------------ 延期审批

    public PendingApproval requestExtension(String id, int extraMinutes, String reason) {
        SlaItem item = require(id);
        synchronized (item) {
            PendingApproval existing = approvalGate.findPendingOf(id, "extension");
            if (existing != null) {
                return existing;
            }
            PendingApproval a = approvalGate.request(id, "extension",
                    "监控项 " + id + " 延期 " + extraMinutes + " 分钟（" + reason + "）",
                    checkpointStore.count(runId(item)));
            checkpoint(item, "extension_pending");
            audit.record(id, "extension", "客服", "request_extension",
                    "提交延期审批 " + a.getApprovalId() + "，追加 " + extraMinutes + " 分钟", 0, "pending");
            return a;
        }
    }

    public Map<String, Object> approveExtension(String approvalId, String operator, String comment) {
        PendingApproval a = approvalGate.get(approvalId);
        if (!a.isPending()) {
            throw new IllegalStateException("该审批已处理，不能重复决策");
        }
        SlaItem item = require(a.getSubjectId());
        synchronized (item) {
            a.decide(PendingApproval.Decision.APPROVED, operator, comment);
            int extra = parseExtraMinutes(a.getSummary());
            item.setDueAt(item.getDueAt().plus(Duration.ofMinutes(extra)));
            item.setExtendedMinutes(item.getExtendedMinutes() + extra);
            // 延期改变了承诺时长，把状态拉回监控中重新评估
            item.restoreState(MonitorState.MONITORING);
            checkpoint(item, "extension_approved");
            audit.record(item.getId(), "extension", operator, "approve_extension",
                    "延期通过，追加 " + extra + " 分钟，状态回到监控中", 0, "ok");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("approval", a.toView());
            m.put("item", item.toView(Instant.now()));
            return m;
        }
    }

    public Map<String, Object> rejectExtension(String approvalId, String operator, String comment) {
        PendingApproval a = approvalGate.get(approvalId);
        if (!a.isPending()) {
            throw new IllegalStateException("该审批已处理，不能重复决策");
        }
        SlaItem item = require(a.getSubjectId());
        synchronized (item) {
            a.decide(PendingApproval.Decision.REJECTED, operator, comment);
            checkpoint(item, "extension_rejected");
            audit.record(item.getId(), "extension", operator, "reject_extension",
                    "延期驳回：" + (comment == null ? "未说明" : comment), 0, "rejected");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("approval", a.toView());
            m.put("item", item.toView(Instant.now()));
            return m;
        }
    }

    private int parseExtraMinutes(String summary) {
        // summary 里带 "延期 60 分钟"，解析失败按 30 分钟处理
        try {
            int idx = summary.indexOf("延期");
            int end = summary.indexOf("分钟", idx);
            String num = summary.substring(idx + 2, end).trim();
            return Integer.parseInt(num);
        } catch (RuntimeException e) {
            return 30;
        }
    }

    // ------------------------------------------------------------ 崩溃 / 恢复

    public Map<String, Object> simulateCrash(Instant now, int afterItems) {
        int before = items.size();
        try {
            scanBatch(now, afterItems);
        } catch (CrashSimulatedException e) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("crashed", true);
            m.put("message", e.getMessage());
            m.put("itemsBefore", before);
            m.put("memoryPurged", true);
            m.put("checkpointRuns", checkpointStore.listRuns().size());
            return m;
        }
        return Map.of("crashed", false, "reason", "未触发崩溃（处理条数不足）");
    }

    /** 从检查点重建全部未完结项，再继续批量扫描 */
    public Map<String, Object> resumeBatch(Instant now) {
        int rebuilt = 0;
        for (String runId : checkpointStore.listRuns()) {
            Optional<Checkpoint> last = checkpointStore.loadLatest(runId);
            if (last.isEmpty()) {
                continue;
            }
            try {
                SlaItem item = mapper.readValue(last.get().payload(), SlaItem.class);
                if (!item.getState().isTerminal()) {
                    items.putIfAbsent(item.getId(), item);
                    rebuilt++;
                }
            } catch (Exception ignore) {
                // 坏行跳过
            }
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("rebuilt", rebuilt);
        r.put("scan", scanBatch(now, null));
        return r;
    }

    // ------------------------------------------------------------ 看板

    public Map<String, Object> dashboard(Instant now) {
        long total = items.size();
        long open = items.values().stream().filter(i -> i.getState().isOpen()).count();
        long atRisk = items.values().stream()
                .filter(i -> i.getState() == MonitorState.AT_RISK
                        || i.getState() == MonitorState.REMINDED
                        || i.getState() == MonitorState.ESCALATED
                        || i.getState() == MonitorState.ALERTED).count();
        long breached = items.values().stream()
                .filter(i -> i.getState() == MonitorState.BREACHED).count();
        long met = items.values().stream()
                .filter(i -> MonitorState.MET.name().equals(i.getOutcome())).count();
        long breachedTotal = items.values().stream()
                .filter(i -> "BREACHED".equals(i.getOutcome())).count();
        long finished = met + breachedTotal;
        double compliance = finished == 0 ? 100.0
                : Math.round(met * 1000.0 / finished) / 10.0;
        long predicted = items.values().stream()
                .filter(i -> i.predictedBreach(now)).count();
        long nudges = audit.viewEvents(null).stream()
                .filter(e -> "nudge".equals(e.get("step"))).count();

        Map<String, Object> tierRates = new LinkedHashMap<>();
        for (SlaPolicy.Tier tier : SlaPolicy.Tier.values()) {
            long tm = items.values().stream()
                    .filter(i -> tier.name().equals(i.getTier()) && "MET".equals(i.getOutcome())).count();
            long tb = items.values().stream()
                    .filter(i -> tier.name().equals(i.getTier()) && "BREACHED".equals(i.getOutcome())).count();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("met", tm);
            row.put("breached", tb);
            row.put("rate", tm + tb == 0 ? 100.0 : Math.round(tm * 1000.0 / (tm + tb)) / 10.0);
            tierRates.put(tier.name(), row);
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", total);
        m.put("open", open);
        m.put("atRisk", atRisk);
        m.put("breached", breached);
        m.put("met", met);
        m.put("archived", items.values().stream()
                .filter(i -> i.getState() == MonitorState.ARCHIVED).count());
        m.put("compliancePct", compliance);
        m.put("predictedBreach", predicted);
        m.put("nudgesSent", nudges);
        m.put("pendingApprovals", approvalGate.listPending().size());
        m.put("checkpointRuns", checkpointStore.listRuns().size());
        m.put("tierRates", tierRates);
        m.put("policy", SlaPolicy.matrix());
        m.put("events", audit.viewEvents(null));
        m.put("trend", trend(now));
        return m;
    }

    /** 近 7 天达标率趋势（累计口径：当天结束时已完成项中达标占比） */
    public List<Map<String, Object>> trend(Instant now) {
        ZoneId zone = ZoneId.of("Asia/Shanghai");
        LocalDate today = now.atZone(zone).toLocalDate();
        List<Map<String, Object>> points = new ArrayList<>();
        for (int i = 6; i >= 0; i--) {
            LocalDate day = today.minusDays(i);
            Instant end = day.plusDays(1).atStartOfDay(zone).toInstant();
            long met = 0;
            long breach = 0;
            for (SlaItem item : items.values()) {
                if (item.getOutcome() == null || item.getDueAt() == null) {
                    continue;
                }
                if (item.getDueAt().isAfter(end)) {
                    continue;
                }
                if ("MET".equals(item.getOutcome())) {
                    met++;
                } else {
                    breach++;
                }
            }
            long total = met + breach;
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("date", day.toString().substring(5));
            p.put("rate", total == 0 ? 100.0 : Math.round(met * 1000.0 / total) / 10.0);
            p.put("met", met);
            p.put("breached", breach);
            points.add(p);
        }
        return points;
    }

    public List<Map<String, Object>> checkpointsOf(String id) {
        return checkpointStore.loadAll("RUN-" + id).stream().map(cp -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", cp.seq());
            m.put("step", cp.step());
            m.put("state", cp.state());
            m.put("createdAt", cp.createdAt());
            return m;
        }).toList();
    }

    public void resetAll() {
        for (SlaItem item : items.values()) {
            checkpointStore.clear(runId(item));
        }
        items.clear();
        audit.reset();
    }

    private void checkpoint(SlaItem item, String step) {
        try {
            long seq = checkpointStore.count(runId(item)) + 1;
            checkpointStore.append(runId(item), seq, step, item.getState().name(),
                    mapper.writeValueAsString(item));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("监控项序列化失败", e);
        }
    }

    private String runId(SlaItem item) {
        return "RUN-" + item.getId();
    }
}
