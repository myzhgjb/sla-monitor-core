package com.myzhgjb.slamonitor.domain;

import com.myzhgjb.slamonitor.statemachine.MonitorState;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一条 SLA 监控项：某个客户、某个指标、某个责任人的一次承诺。
 *
 * <p>状态由"剩余占比"驱动，催办等级与状态一一对应；
 * 延期审批通过后由 {@link #restoreState} 把状态拉回监控中（这是政策变更，不算普通流转）。</p>
 */
public class SlaItem {

    private String id;
    private String customer;
    private String tier = "SILVER";
    private String metric = "RESOLVE";
    private String owner;
    private MonitorState state = MonitorState.CREATED;

    private int thresholdMinutes;
    private int extendedMinutes;
    private Instant startedAt = Instant.now();
    private Instant dueAt = Instant.now();
    private Instant createdAt = Instant.now();

    private int progressPct;
    private List<Nudge> reminders = new ArrayList<>();

    private String breachReason;
    private String breachNote;
    private String outcome;
    private Instant metAt;
    private Instant breachedAt;
    private Instant archivedAt;

    public SlaItem() {
    }

    public SlaItem(String id, String customer, String tier, String metric, String owner,
                   int thresholdMinutes, Instant startedAt, int progressPct) {
        this.id = id;
        this.customer = customer;
        this.tier = tier;
        this.metric = metric;
        this.owner = owner;
        this.thresholdMinutes = thresholdMinutes;
        this.startedAt = startedAt;
        this.dueAt = startedAt.plus(Duration.ofMinutes(thresholdMinutes));
        this.createdAt = Instant.now();
        this.progressPct = progressPct;
    }

    public void moveTo(MonitorState next) {
        this.state = this.state.requireTransitionTo(next);
    }

    /**
     * 延期审批通过后重置状态：承诺时长变了，原先的"告警/升级"结论作废。
     * 这不是普通流转，因此绕过白名单，但会在审计里单独留痕。
     */
    public void restoreState(MonitorState target) {
        this.state = target;
    }

    public long remainingSeconds(Instant now) {
        return Duration.between(now, dueAt).getSeconds();
    }

    public double remainingRatio(Instant now) {
        long total = dueAt.toEpochMilli() - startedAt.toEpochMilli();
        if (total <= 0) {
            return 0;
        }
        long left = dueAt.toEpochMilli() - now.toEpochMilli();
        return left <= 0 ? 0 : (double) left / total;
    }

    /** 进度落后于时间进度即预测可能违约 */
    public boolean predictedBreach(Instant now) {
        if (!state.isOpen()) {
            return false;
        }
        double elapsed = 1 - remainingRatio(now);
        return progressPct + 15 < elapsed * 100;
    }

    public Map<String, Object> toView(Instant now) {
        long remaining = remainingSeconds(now);
        double ratio = remainingRatio(now);
        boolean breached = remaining <= 0;
        String risk;
        if (breached) {
            risk = "red";
        } else if (ratio <= 0.1) {
            risk = "red";
        } else if (ratio <= 0.3) {
            risk = "amber";
        } else {
            risk = "green";
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("customer", customer);
        m.put("tier", tier);
        m.put("tierLabel", SlaPolicy.Tier.of(tier).getLabel());
        m.put("metric", metric);
        m.put("metricLabel", SlaPolicy.Metric.of(metric).getLabel());
        m.put("owner", owner);
        m.put("state", state.name());
        m.put("stateLabel", stateLabel(state));
        m.put("thresholdMinutes", thresholdMinutes);
        m.put("extendedMinutes", extendedMinutes);
        m.put("startedAt", startedAt == null ? null : startedAt.toString());
        m.put("dueAt", dueAt == null ? null : dueAt.toString());
        m.put("remainingMinutes", Math.max(0, remaining / 60));
        m.put("remainingSeconds", Math.max(0, remaining));
        m.put("elapsedPercent", Math.min(100, Math.max(0, (int) Math.round((1 - ratio) * 100))));
        m.put("progressPct", progressPct);
        m.put("predictedBreach", predictedBreach(now));
        m.put("riskColor", risk);
        m.put("reminders", reminders);
        m.put("nudgeCount", reminders.size());
        m.put("breachReason", breachReason);
        m.put("breachNote", breachNote);
        m.put("outcome", outcome);
        m.put("metAt", metAt == null ? null : metAt.toString());
        m.put("breachedAt", breachedAt == null ? null : breachedAt.toString());
        m.put("archivedAt", archivedAt == null ? null : archivedAt.toString());
        return m;
    }

    public static String stateLabel(MonitorState s) {
        return switch (s) {
            case CREATED -> "已创建";
            case MONITORING -> "监控中";
            case AT_RISK -> "预警";
            case REMINDED -> "已提醒";
            case ESCALATED -> "已升级";
            case ALERTED -> "已告警";
            case MET -> "已达标";
            case BREACHED -> "已违约";
            case ARCHIVED -> "已归档";
        };
    }

    // ------------------------------------------------------------ getter / setter

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getCustomer() { return customer; }
    public void setCustomer(String customer) { this.customer = customer; }

    public String getTier() { return tier; }
    public void setTier(String tier) { this.tier = tier; }

    public String getMetric() { return metric; }
    public void setMetric(String metric) { this.metric = metric; }

    public String getOwner() { return owner; }
    public void setOwner(String owner) { this.owner = owner; }

    public MonitorState getState() { return state; }
    public void setState(MonitorState state) { this.state = state; }

    public int getThresholdMinutes() { return thresholdMinutes; }
    public void setThresholdMinutes(int thresholdMinutes) { this.thresholdMinutes = thresholdMinutes; }

    public int getExtendedMinutes() { return extendedMinutes; }
    public void setExtendedMinutes(int extendedMinutes) { this.extendedMinutes = extendedMinutes; }

    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant startedAt) { this.startedAt = startedAt; }

    public Instant getDueAt() { return dueAt; }
    public void setDueAt(Instant dueAt) { this.dueAt = dueAt; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public int getProgressPct() { return progressPct; }
    public void setProgressPct(int progressPct) { this.progressPct = progressPct; }

    public List<Nudge> getReminders() { return reminders; }
    public void setReminders(List<Nudge> reminders) { this.reminders = reminders; }

    public String getBreachReason() { return breachReason; }
    public void setBreachReason(String breachReason) { this.breachReason = breachReason; }

    public String getBreachNote() { return breachNote; }
    public void setBreachNote(String breachNote) { this.breachNote = breachNote; }

    public String getOutcome() { return outcome; }
    public void setOutcome(String outcome) { this.outcome = outcome; }

    public Instant getMetAt() { return metAt; }
    public void setMetAt(Instant metAt) { this.metAt = metAt; }

    public Instant getBreachedAt() { return breachedAt; }
    public void setBreachedAt(Instant breachedAt) { this.breachedAt = breachedAt; }

    public Instant getArchivedAt() { return archivedAt; }
    public void setArchivedAt(Instant archivedAt) { this.archivedAt = archivedAt; }
}
