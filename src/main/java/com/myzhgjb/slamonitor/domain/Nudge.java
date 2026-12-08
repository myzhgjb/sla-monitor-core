package com.myzhgjb.slamonitor.domain;

/** 一次催办记录。level: 1 提醒 / 2 升级 / 3 告警。 */
public record Nudge(int level, String label, String at, String channel, String key) {
}
