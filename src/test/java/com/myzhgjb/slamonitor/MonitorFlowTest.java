package com.myzhgjb.slamonitor;

import com.myzhgjb.slamonitor.approval.ApprovalGate;
import com.myzhgjb.slamonitor.approval.PendingApproval;
import com.myzhgjb.slamonitor.domain.SlaItem;
import com.myzhgjb.slamonitor.domain.SlaPolicy;
import com.myzhgjb.slamonitor.engine.MonitorEngine;
import com.myzhgjb.slamonitor.idempotency.IdempotencyService;
import com.myzhgjb.slamonitor.statemachine.MonitorState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** SLA 监控的阶梯推进、催办幂等、批量崩溃恢复与延期审批。 */
class MonitorFlowTest {

    private static final Instant BASE = Instant.parse("2026-06-01T02:00:00Z");

    private Fixture f;

    @BeforeEach
    void setUp() {
        f = new Fixture();
    }

    @AfterEach
    void tearDown() {
        f.cleanup();
    }

    private SlaItem create(String tier, String metric, int elapsedMinutes) {
        return f.engine.createItem("测试客户", tier, metric, "陈果",
                BASE.minus(Duration.ofMinutes(elapsedMinutes)), 30);
    }

    @Test
    @DisplayName("政策矩阵：三类指标 × 三个等级阈值各不相同")
    void policyMatrix() {
        assertEquals(15, SlaPolicy.thresholdMinutes(SlaPolicy.Metric.RESPONSE, SlaPolicy.Tier.GOLD));
        assertEquals(30, SlaPolicy.thresholdMinutes(SlaPolicy.Metric.RESPONSE, SlaPolicy.Tier.SILVER));
        assertEquals(60, SlaPolicy.thresholdMinutes(SlaPolicy.Metric.RESPONSE, SlaPolicy.Tier.BRONZE));
        assertEquals(240, SlaPolicy.thresholdMinutes(SlaPolicy.Metric.RESOLVE, SlaPolicy.Tier.GOLD));
        assertEquals(120, SlaPolicy.thresholdMinutes(SlaPolicy.Metric.RESTORE, SlaPolicy.Tier.SILVER));
    }

    @Test
    @DisplayName("非法状态跳步被拒绝：CREATED 不能直接归档")
    void illegalTransitionRejected() {
        assertThrows(IllegalStateException.class,
                () -> MonitorState.CREATED.requireTransitionTo(MonitorState.ARCHIVED));
        assertThrows(IllegalStateException.class,
                () -> MonitorState.ARCHIVED.requireTransitionTo(MonitorState.MONITORING));
        assertTrue(MonitorState.ARCHIVED.isTerminal());
    }

    @Test
    @DisplayName("创建时按政策自动算出截止时间")
    void dueAtComputedFromPolicy() {
        SlaItem item = f.engine.createItem("星环科技", "GOLD", "RESPONSE", "陈果", BASE, 0);
        assertEquals(15, item.getThresholdMinutes());
        assertEquals(BASE.plus(Duration.ofMinutes(15)), item.getDueAt());
        assertEquals(MonitorState.CREATED, item.getState());
    }

    @Test
    @DisplayName("剩余 30% 以内进入预警区（AT_RISK），但不发催办")
    void scanEntersAtRisk() {
        SlaItem item = create("SILVER", "RESOLVE", 370); // 480 分钟阈值，剩余 110/480 ≈ 23%
        f.engine.scanBatch(BASE, null);
        assertEquals(MonitorState.AT_RISK, f.engine.require(item.getId()).getState(),
                "23% 只越过 30% 预警线，尚未触及 20% 提醒线");
        assertEquals(0, f.nudgeCount());
    }

    @Test
    @DisplayName("进入提醒只发一条，重复扫描不重复发送")
    void reminderIsIdempotent() {
        SlaItem item = create("SILVER", "RESOLVE", 400); // 剩余 80/480 ≈ 16.7%
        f.engine.scanBatch(BASE, null);
        assertEquals(MonitorState.REMINDED, f.engine.require(item.getId()).getState());
        assertEquals(1, f.nudgeCount());

        f.engine.scanBatch(BASE, null);
        f.engine.scanBatch(BASE, null);
        assertEquals(1, f.nudgeCount(), "重复扫描不应重复催办");
        assertEquals(1, f.engine.require(item.getId()).getReminders().size());
    }

    @Test
    @DisplayName("从提醒逐级升到升级 / 告警，每级各一条")
    void ladderEscalatesStepByStep() {
        SlaItem item = create("BRONZE", "RESTORE", 218); // 240 阈值，剩余 22/240 ≈ 9.2%
        f.engine.scanBatch(BASE, null);
        assertEquals(MonitorState.ESCALATED, f.engine.require(item.getId()).getState());
        assertEquals(2, f.nudgeCount(), "提醒 + 升级 各一条");

        f.engine.scanBatch(BASE.plus(Duration.ofMinutes(15)), null); // 剩余 7/240 ≈ 2.9%
        assertEquals(MonitorState.ALERTED, f.engine.require(item.getId()).getState());
        assertEquals(3, f.nudgeCount());
        assertEquals(List.of(1, 2, 3), f.engine.require(item.getId()).getReminders()
                .stream().map(n -> n.level()).toList());
    }

    @Test
    @DisplayName("超时后自动判违约，状态与 outcome 一致")
    void overdueBecomesBreached() {
        SlaItem item = create("GOLD", "RESTORE", 75); // 60 阈值，已超时
        f.engine.scanBatch(BASE, null);
        SlaItem cur = f.engine.require(item.getId());
        assertEquals(MonitorState.BREACHED, cur.getState());
        assertEquals("BREACHED", cur.getOutcome());
        assertNotNull(cur.getBreachedAt());
    }

    @Test
    @DisplayName("违约归档必须给原因，归档后不可再改")
    void archiveRequiresReasonAndIsFinal() {
        SlaItem item = create("GOLD", "RESTORE", 75);
        f.engine.scanBatch(BASE, null);
        f.engine.archive(item.getId(), "DEPENDENCY", "等第三方回调", "管理员", BASE);

        SlaItem cur = f.engine.require(item.getId());
        assertEquals(MonitorState.ARCHIVED, cur.getState());
        assertEquals("DEPENDENCY", cur.getBreachReason());
        assertThrows(IllegalStateException.class,
                () -> f.engine.archive(item.getId(), "OTHER", "再归档一次", "管理员", BASE));
    }

    @Test
    @DisplayName("未违约直接归档被拒绝")
    void archiveOpenItemRejected() {
        SlaItem item = create("GOLD", "RESOLVE", 10);
        assertThrows(IllegalStateException.class,
                () -> f.engine.archive(item.getId(), "OTHER", "提前归档", "管理员", BASE));
    }

    @Test
    @DisplayName("达标统计：2 达标 1 违约 → 66.7%")
    void complianceRate() {
        SlaItem m1 = create("GOLD", "RESPONSE", 5);
        SlaItem m2 = create("SILVER", "RESPONSE", 5);
        SlaItem b1 = create("BRONZE", "RESPONSE", 90);
        f.engine.markMet(m1.getId(), "客服", BASE);
        f.engine.markMet(m2.getId(), "客服", BASE);
        f.engine.scanBatch(BASE, null);

        Map<String, Object> d = f.engine.dashboard(BASE);
        assertEquals(66.7, (Double) d.get("compliancePct"), 0.01);
        assertEquals(2L, ((Number) d.get("met")).longValue());
        assertEquals(1L, ((Number) d.get("breached")).longValue(), "1 条违约仍在 BREACHED");
        assertEquals(0L, ((Number) d.get("predictedBreach")).longValue(), "已结束的项不参与预测");
    }

    @Test
    @DisplayName("预测违约：进度落后于时间进度时提前标红")
    void predictedBreach() {
        SlaItem slow = f.engine.createItem("慢客户", "SILVER", "RESOLVE", "林一",
                BASE.minus(Duration.ofMinutes(300)), 20); // 时间过 62%，进度 20%
        SlaItem fast = f.engine.createItem("快客户", "SILVER", "RESOLVE", "林一",
                BASE.minus(Duration.ofMinutes(300)), 90);
        assertTrue(f.engine.require(slow.getId()).predictedBreach(BASE));
        assertFalse(f.engine.require(fast.getId()).predictedBreach(BASE));
    }

    @Test
    @DisplayName("延期审批通过后截止时间顺延、状态回到监控中")
    void extensionApproved() {
        SlaItem item = create("BRONZE", "RESTORE", 218);
        f.engine.scanBatch(BASE, null);
        assertEquals(MonitorState.ESCALATED, f.engine.require(item.getId()).getState());
        Instant dueBefore = f.engine.require(item.getId()).getDueAt();

        PendingApproval a = f.engine.requestExtension(item.getId(), 60, "机房断电");
        Map<String, Object> r = f.engine.approveExtension(a.getApprovalId(), "SLA 主管", "同意");

        SlaItem cur = f.engine.require(item.getId());
        assertEquals(dueBefore.plus(Duration.ofMinutes(60)), cur.getDueAt());
        assertEquals(60, cur.getExtendedMinutes());
        assertEquals(MonitorState.MONITORING, cur.getState());
        assertNotNull(r.get("item"));
        assertThrows(IllegalStateException.class,
                () -> f.engine.approveExtension(a.getApprovalId(), "SLA 主管", "再点一次"));
    }

    @Test
    @DisplayName("延期审批队列持久化，重启后仍可处理")
    void approvalQueuePersists() {
        SlaItem item = create("BRONZE", "RESTORE", 218);
        f.engine.scanBatch(BASE, null);
        PendingApproval a = f.engine.requestExtension(item.getId(), 30, "申请延期");

        ApprovalGate restarted = new ApprovalGate(30, f.dataDir.toString());
        restarted.load();
        assertEquals(1, restarted.listPending().size());
        assertEquals(a.getApprovalId(), restarted.listPending().get(0).getApprovalId());
    }

    @Test
    @DisplayName("批量扫描中途崩溃：内存清空，恢复后不重复催办")
    void batchCrashAndResumeNoDuplicateNudge() {
        for (int i = 0; i < 3; i++) {
            f.engine.createItem("客户" + i, "GOLD", "RESTORE", "周航",
                    BASE.minus(Duration.ofMinutes(90)), 60);
        }
        Map<String, Object> crash = f.engine.simulateCrash(BASE, 2);
        assertEquals(Boolean.TRUE, crash.get("crashed"));
        assertEquals(Boolean.TRUE, crash.get("memoryPurged"));

        f.engine.resumeBatch(BASE);
        assertEquals(3, f.engine.list().size(), "恢复后应重建全部监控项");
        assertEquals(9, f.nudgeCount(), "每项 3 级催办，各一条，共 9 条");
        for (SlaItem item : f.engine.list()) {
            assertEquals(3, item.getReminders().size());
            assertEquals(MonitorState.BREACHED, item.getState());
        }
    }

    @Test
    @DisplayName("检查点写入完整，序号无缺口；坏行被跳过")
    void checkpointsIntactAndCorruptionTolerated() throws Exception {
        SlaItem item = create("GOLD", "RESTORE", 75);
        f.engine.scanBatch(BASE, null);
        assertEquals(0, f.store.firstGap("RUN-" + item.getId()));
        int before = f.checkpoints(item.getId()).size();
        assertTrue(before >= 4, "create + 三次状态推进");

        java.nio.file.Path file = f.store.getBaseDir().resolve("RUN-" + item.getId() + ".jsonl");
        java.nio.file.Files.writeString(file, "{\"runId\":\"RUN-" + item.getId() + "\",\"seq\":99",
                java.nio.charset.StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.APPEND);
        assertEquals(before, f.checkpoints(item.getId()).size());
    }

    @Test
    @DisplayName("重启后扫描检查点，未完结项自动回到内存")
    void recoverUnfinishedAfterRestart() {
        SlaItem open = create("SILVER", "RESOLVE", 100);
        SlaItem done = create("GOLD", "RESPONSE", 5);
        f.engine.markMet(done.getId(), "客服", BASE);
        f.engine.archive(done.getId(), "OTHER", "达标归档", "管理员", BASE);

        MonitorEngine restarted = new MonitorEngine(f.store,
                new IdempotencyService(f.dataDir.toString()),
                new ApprovalGate(30, f.dataDir.toString()),
                new com.myzhgjb.slamonitor.audit.AuditService(f.dataDir.toString()));
        restarted.recoverUnfinished();

        assertNotNull(restarted.require(open.getId()));
        assertThrows(IllegalArgumentException.class, () -> restarted.require(done.getId()));
    }

    @Test
    @DisplayName("趋势返回 7 个点，按累计口径计算达标率")
    void trendHasSevenPoints() {
        SlaItem met = f.engine.createItem("达标客户", "GOLD", "RESPONSE", "陈果",
                BASE.minus(Duration.ofDays(2)), 100);
        f.engine.markMet(met.getId(), "客服", BASE.minus(Duration.ofDays(2)).plus(Duration.ofMinutes(5)));
        f.engine.archive(met.getId(), "OTHER", "达标", "管理员", BASE);

        List<Map<String, Object>> trend = f.engine.dashboard(BASE).get("trend") instanceof List
                ? (List<Map<String, Object>>) f.engine.dashboard(BASE).get("trend") : List.of();
        assertEquals(7, trend.size());
        assertTrue(trend.get(6).containsKey("rate"));
    }
}
