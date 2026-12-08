package com.myzhgjb.slamonitor;

import com.myzhgjb.slamonitor.approval.ApprovalGate;
import com.myzhgjb.slamonitor.audit.AuditService;
import com.myzhgjb.slamonitor.checkpoint.Checkpoint;
import com.myzhgjb.slamonitor.checkpoint.CheckpointStore;
import com.myzhgjb.slamonitor.engine.MonitorEngine;
import com.myzhgjb.slamonitor.idempotency.IdempotencyService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/** 手工装配夹具：不启动 Spring，测试毫秒级完成。 */
class Fixture {

    final Path dataDir;
    final CheckpointStore store;
    final IdempotencyService idem;
    final ApprovalGate approvals;
    final AuditService audit;
    final MonitorEngine engine;

    Fixture() {
        try {
            this.dataDir = Files.createTempDirectory("sla-test-");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        this.store = new CheckpointStore(dataDir.toString());
        this.idem = new IdempotencyService(dataDir.toString());
        this.approvals = new ApprovalGate(30, dataDir.toString());
        this.approvals.load();
        this.audit = new AuditService(dataDir.toString());
        this.engine = new MonitorEngine(store, idem, approvals, audit);
    }

    List<Checkpoint> checkpoints(String id) {
        return store.loadAll("RUN-" + id);
    }

    long nudgeCount() {
        return audit.viewEvents(null).stream()
                .filter(e -> "nudge".equals(e.get("step")))
                .count();
    }

    void cleanup() {
        try (Stream<Path> walk = Files.walk(dataDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignore) {
                }
            });
        } catch (IOException ignore) {
        }
    }
}
