package com.myzhgjb.slamonitor.statemachine;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * SLA 监控项状态机。
 *
 * <p>监控是单向推进的：随着剩余时间减少，逐级从"正常"滑向"提醒 / 升级 / 告警"，
 * 最终要么达标（MET）、要么违约（BREACHED），归档后不可再改。</p>
 */
public enum MonitorState {

    /** 已创建，尚未纳入扫描 */
    CREATED,
    /** 监控中，剩余时间充裕 */
    MONITORING,
    /** 进入预警区（剩余 ≤ 30%） */
    AT_RISK,
    /** 催办一级：提醒（剩余 ≤ 20%） */
    REMINDED,
    /** 催办二级：升级（剩余 ≤ 10%） */
    ESCALATED,
    /** 催办三级：告警（剩余 ≤ 3%） */
    ALERTED,
    /** 已在目标内完成 */
    MET,
    /** 已违约，等待归档 */
    BREACHED,
    /** 已归档封存，不可再改 */
    ARCHIVED;

    private static final Map<MonitorState, Set<MonitorState>> ALLOWED = new EnumMap<>(MonitorState.class);

    static {
        // 创建时可能已经错过部分预警窗口，允许一次扫描内逐级补推
        ALLOWED.put(CREATED, EnumSet.of(MONITORING, AT_RISK, REMINDED, ESCALATED,
                ALERTED, MET, BREACHED));
        ALLOWED.put(MONITORING, EnumSet.of(AT_RISK, MET, BREACHED, ARCHIVED));
        ALLOWED.put(AT_RISK, EnumSet.of(REMINDED, MET, BREACHED, ARCHIVED));
        ALLOWED.put(REMINDED, EnumSet.of(ESCALATED, MET, BREACHED, ARCHIVED));
        ALLOWED.put(ESCALATED, EnumSet.of(ALERTED, MET, BREACHED, ARCHIVED));
        ALLOWED.put(ALERTED, EnumSet.of(BREACHED, MET, ARCHIVED));
        ALLOWED.put(BREACHED, EnumSet.of(ARCHIVED));
        ALLOWED.put(MET, EnumSet.of(ARCHIVED));
        ALLOWED.put(ARCHIVED, EnumSet.noneOf(MonitorState.class));
    }

    public boolean canTransitionTo(MonitorState next) {
        return ALLOWED.getOrDefault(this, Set.of()).contains(next);
    }

    public Set<MonitorState> allowedNext() {
        return ALLOWED.getOrDefault(this, Set.of());
    }

    public boolean isTerminal() {
        return this == ARCHIVED;
    }

    public boolean isOpen() {
        return this != MET && this != BREACHED && this != ARCHIVED;
    }

    /** 是否已进入催办阶段 */
    public boolean isNudged() {
        return this == REMINDED || this == ESCALATED || this == ALERTED;
    }

    public MonitorState requireTransitionTo(MonitorState next) {
        if (!canTransitionTo(next)) {
            throw new IllegalStateException(
                    "非法状态流转: " + this + " -> " + next + "，允许的下一个状态: " + allowedNext());
        }
        return next;
    }
}
