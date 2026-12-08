package com.myzhgjb.slamonitor.domain;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * SLA 政策矩阵：三类指标 × 三个客户等级，阈值（分钟）各不相同。
 *
 * <p>把阈值集中成表，扫描器只做查表，避免"这个客户为什么是 4 小时"散落在代码里。</p>
 */
public final class SlaPolicy {

    public enum Metric {
        RESPONSE("首次响应"),
        RESOLVE("问题解决"),
        RESTORE("服务恢复");

        private final String label;

        Metric(String label) {
            this.label = label;
        }

        public String getLabel() {
            return label;
        }

        public static Metric of(String name) {
            if (name == null || name.isBlank()) {
                return RESOLVE;
            }
            try {
                return valueOf(name.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                return RESOLVE;
            }
        }
    }

    public enum Tier {
        GOLD("金卡", 1),
        SILVER("银卡", 2),
        BRONZE("铜卡", 3);

        private final String label;
        private final int level;

        Tier(String label, int level) {
            this.label = label;
            this.level = level;
        }

        public String getLabel() {
            return label;
        }

        public int getLevel() {
            return level;
        }

        public static Tier of(String name) {
            if (name == null || name.isBlank()) {
                return SILVER;
            }
            try {
                return valueOf(name.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                return SILVER;
            }
        }
    }

    private static final Map<String, Integer> THRESHOLDS = Map.ofEntries(
            Map.entry("RESPONSE:GOLD", 15), Map.entry("RESPONSE:SILVER", 30), Map.entry("RESPONSE:BRONZE", 60),
            Map.entry("RESOLVE:GOLD", 240), Map.entry("RESOLVE:SILVER", 480), Map.entry("RESOLVE:BRONZE", 960),
            Map.entry("RESTORE:GOLD", 60), Map.entry("RESTORE:SILVER", 120), Map.entry("RESTORE:BRONZE", 240)
    );

    public static int thresholdMinutes(Metric metric, Tier tier) {
        return THRESHOLDS.getOrDefault(metric.name() + ":" + tier.name(), 480);
    }

    /** 前端画政策矩阵用 */
    public static Map<String, Object> matrix() {
        Map<String, Object> m = new LinkedHashMap<>();
        for (Metric metric : Metric.values()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (Tier tier : Tier.values()) {
                row.put(tier.name(), thresholdMinutes(metric, tier));
            }
            m.put(metric.name(), row);
        }
        return m;
    }

    private SlaPolicy() {
    }
}
