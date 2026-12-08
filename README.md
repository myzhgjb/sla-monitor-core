# SLA 监控与催办（SLA Monitor）

面向批量长任务：成千上万条 SLA 承诺同时倒计时，按客户等级分级阈值，逐级提醒 / 升级 / 告警，违约归因归档，批量扫描中途被强杀也能从检查点续跑且不重复催办。

---

## 一、这个项目想解决什么

SLA 监控看起来只是"定时扫表"，真正难的是这四件事：

- **阈值不是一个数**：金卡首次响应 15 分钟、铜卡 1 小时；响应、解决、恢复三类指标各不相同。阈值写死在 if 里，第二天业务改政策就要改代码；
- **催办不能刷屏**：一条快要违约的项每天被扫 96 次，如果每次都发消息，客户和客服都会被淹没；
- **批量任务会被中断**：一次扫描 5 万条，跑到一半进程被 kill，已经推进的条目不能重复催办，没推进的必须继续；
- **违约要能归因**：光统计"违约 37 条"没有意义，要知道是依赖第三方、工单量过大、无人认领还是客户延迟。

本项目用一个可运行的工作台把这四件事全部落地。

---

## 二、核心工程点

### 1. 政策矩阵：三类指标 × 三个等级

`SlaPolicy` 把阈值集中成表（分钟）：

| 指标 | GOLD | SILVER | BRONZE |
|---|---|---|---|
| 首次响应 RESPONSE | 15 | 30 | 60 |
| 问题解决 RESOLVE | 240 | 480 | 960 |
| 服务恢复 RESTORE | 60 | 120 | 240 |

创建监控项时查表算出 `dueAt`，扫描器只做比较。改政策只改一张表，不动业务代码。

### 2. 催办阶梯：30% → 20% → 10% → 3% → 违约

状态机 `CREATED → MONITORING → AT_RISK → REMINDED → ESCALATED → ALERTED → BREACHED → ARCHIVED`，
催办等级与状态严格对应：

| 剩余占比 | 状态 | 动作 |
|---|---|---|
| ≤ 30% | AT_RISK | 预警（不催办） |
| ≤ 20% | REMINDED | 一级催办：提醒 |
| ≤ 10% | ESCALATED | 二级催办：升级 |
| ≤ 3% | ALERTED | 三级催办：告警（电话+IM） |
| ≤ 0 | BREACHED | 判违约，等待归因归档 |

如果一次扫描直接落在很低的区间（例如服务刚接入监控就剩 5%），扫描器会**逐级补推**而不是跳级：既保证每一级通知都留下记录，也保证状态机不出现非法跳步。

### 3. 催办幂等：同一项同一级别只发一次

幂等键 = `nudge:<监控项>:L<级别>`，内容指纹带客户、指标、等级。执行前账本写 `RUNNING`、完成后写 `DONE`；重放命中 `DONE` 直接返回历史回执。监控项自身还保存 `reminders` 列表，已在列表里的级别直接跳过。

测试里连续扫描三次，催办消息数量恒为 1。

### 4. 批量扫描的检查点与崩溃恢复

扫描逐条推进，每推进一个状态写一条 JSONL（seq / step / state / 完整快照）。`/api/crash?after=2` 模拟处理 2 条后进程被强杀：内存中的监控项全部丢弃，只剩磁盘检查点；`/api/resume` 扫描检查点重建全部未完结项，再继续扫描。

实测：3 条已超时项，崩溃后恢复，每项催办恰好 3 条（共 9 条），状态全部正确落到 `BREACHED`，没有重复消息。

### 5. 延期审批门禁 + 违约归档

延期会改变承诺时长，属于敏感动作：先创建审批并落盘，`approve` 后才顺延 `dueAt` 并把状态拉回 `MONITORING` 重新评估，`reject` 保持原状，重复决策抛异常。

违约必须归档并给出原因分类（依赖第三方 / 工单量过大 / 无人认领 / 客户延迟 / 其他），归档后 `ARCHIVED` 为终态，不可再改。

---

## 三、架构

```
┌──────────────────────────────────────────────────────────┐
│  工作台（原生 HTML/CSS/JS）                               │
│  环形达标率 · 分级条形 · 趋势 SVG · 即将违约 · 催办记录    │
└───────────────────────┬──────────────────────────────────┘
                        │ fetch /api/*
┌───────────────────────▼──────────────────────────────────┐
│ MonitorController                                        │
└───────────────────────┬──────────────────────────────────┘
                        │
┌───────────────────────▼──────────────────────────────────┐
│ MonitorEngine（批量扫描）                                 │
│ 逐条推进 → 催办幂等 → 检查点 → 审计                        │
└──┬──────────┬──────────┬──────────┬─────────────────────┘
   │          │          │          │
Checkpoint  Idempotency Approval   SlaPolicy
  JSONL       账本       队列       政策矩阵
```

状态流转：

```
CREATED → MONITORING → AT_RISK → REMINDED → ESCALATED → ALERTED → BREACHED → ARCHIVED
              │            │         │          │           │
              └────────────┴─────────┴──────────┴───────────┴──► MET → ARCHIVED
```

---

## 四、目录结构

```
sla-monitor
├── pom.xml
├── README.md
├── screenshots
│   ├── 01-workbench.png
│   └── 02-item-detail.png
└── src
    ├── main
    │   ├── java/com/myzhgjb/slamonitor
    │   │   ├── SlaMonitorApplication.java
    │   │   ├── statemachine/MonitorState.java
    │   │   ├── domain/{SlaItem,Nudge,SlaPolicy}.java
    │   │   ├── checkpoint/{Checkpoint,CheckpointStore}.java
    │   │   ├── idempotency/IdempotencyService.java
    │   │   ├── approval/{PendingApproval,ApprovalGate}.java
    │   │   ├── audit/AuditService.java
    │   │   ├── engine/{MonitorEngine,CrashSimulatedException}.java
    │   │   └── api/MonitorController.java
    │   └── resources
    │       ├── application.yml
    │       └── static/{index.html,style.css,app.js}
    └── test/java/com/myzhgjb/slamonitor
        ├── Fixture.java
        └── MonitorFlowTest.java
```

---

## 五、运行

### 1. 环境要求

JDK 17、Maven 3.9+；无数据库、无 npm、无 CDN。

### 2. 打包

```bash
export PATH="$HOME/.workbuddy/binaries/maven/apache-maven-3.9.9/bin:$PATH"
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B clean package -DskipTests
```

真实输出（节选）：

```
[INFO] Building sla-monitor 1.0.0
[INFO] Building jar: .../target/sla-monitor-1.0.0.jar
[INFO] BUILD SUCCESS
```

### 3. 启动

```bash
java -jar target/sla-monitor-1.0.0.jar --server.port=8142
```

真实启动日志（节选）：

```
Tomcat initialized with port 8142 (http)
Adding welcome page: class path resource [static/index.html]
Started SlaMonitorApplication in 13.274 seconds (process running for 14.705)
```

### 4. 打开工作台 / 调接口示例

访问 `http://127.0.0.1:8142/`，首次加载自动生成演示数据（6 条进行中 + 6 条已归档）。

```bash
# 批量扫描
curl -X POST http://127.0.0.1:8142/api/scan

# 模拟批处理在第 2 条后被杀 → 从检查点恢复
curl -X POST "http://127.0.0.1:8142/api/crash?after=2"
curl -X POST http://127.0.0.1:8142/api/resume

# 申请延期 → 主管批准
curl -X POST http://127.0.0.1:8142/api/items/SLA-xxx/extension \
  -H "Content-Type: application/json" -d '{"extraMinutes":60,"reason":"机房断电"}'
curl -X POST http://127.0.0.1:8142/api/approvals/AP-xxx/approve \
  -H "Content-Type: application/json" -d '{"operator":"SLA 主管"}'

# 违约归档（必须给原因）
curl -X POST http://127.0.0.1:8142/api/items/SLA-xxx/archive \
  -H "Content-Type: application/json" -d '{"reason":"DEPENDENCY","note":"等第三方回调"}'
```

### 5. 跑测试

```bash
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B test
```

真实结果：

```
[INFO] Tests run: 17, Failures: 0, Errors: 0, Skipped: 0 -- in com.myzhgjb.slamonitor.MonitorFlowTest
[INFO] Tests run: 17, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

---

## 六、运行截图

### 01-workbench.png — 达标率、趋势与批量扫描

![](screenshots/01-workbench.png)

从图里能看到：

- 左侧环形图用 CSS `conic-gradient` 画出 57.1% 达标率，右侧三根分级条形分别是金卡 66.7%、银卡 50%、铜卡 50%；
- 中间 SVG 折线是近 7 天累计达标率（100 → 80 → 66.7 → 57.1）；
- 右侧"即将违约"按剩余时间升序，红 / 黄条区分告警与预警，倒计时显示"剩 2 分钟"；
- 监控明细表里 6 条已归档项剩余列显示"—"，3 条进行中项分别处于监控中 / 已升级 / 已告警；
- 右下催办记录中 L1/L2/L3 各一条，含回执号与幂等键前缀，可见"同项同级别只发一次"。

### 02-item-detail.png — 详情抽屉：催办与检查点

![](screenshots/02-item-detail.png)

从图里能看到：

- 抽屉展示违约项"蓝鲸零售 / 服务恢复 / 金卡"，状态徽章为"已违约"，剩余"已超时 / 60 分"；
- 催办记录 3 条：L1 提醒（IM+邮件）、L2 升级、L3 告警（电话+IM），每条带幂等键；
- 检查点 7 条完整链路：create → scan_monitoring → scan_at_risk → scan_reminded → scan_escalated → scan_alerted → scan_breached；
- 审计区能看到 breach 与三条 nudge 的先后顺序；
- 背景中仍可见主工作台，说明抽屉是叠加层而非新页面。

---

## 七、接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/dashboard` | KPI、分级达标率、趋势、政策矩阵、审计 |
| GET | `/api/items` | 监控项列表（实时计算剩余占比） |
| GET | `/api/items/{id}` | 详情 + 检查点 + 审计 |
| POST | `/api/items` | 新建监控项 |
| POST | `/api/scan` | 批量扫描（逐条推进 + 催办） |
| POST | `/api/crash?after=N` | 模拟批处理被强杀 |
| POST | `/api/resume` | 从检查点重建并继续扫描 |
| POST | `/api/items/{id}/met` | 标记达标 |
| POST | `/api/items/{id}/archive` | 违约归档（原因必填） |
| POST | `/api/items/{id}/extension` | 提交延期审批 |
| GET | `/api/approvals` | 待审批列表 |
| POST | `/api/approvals/{id}/approve` | 批准延期 |
| POST | `/api/approvals/{id}/reject` | 驳回延期 |
| POST | `/api/demo` | 生成演示数据 |
| POST | `/api/reset` | 清空演示数据 |

---

## 八、实测数据

演示数据（12 条，6 条进行中 + 6 条已归档）：

| 指标 | 数值 | 说明 |
|---|---|---|
| 监控项总数 | 12 | 覆盖全生命周期 |
| 进行中 | 5 | 监控中 / 预警 / 已升级 / 已告警 |
| 预警与催办 | 3 | 越过 30% 预警线 |
| 当前违约 | 1 | 等待归因归档 |
| 达标 / 违约 | 4 / 3 | 累计口径 |
| 整体达标率 | 57.1% | 达标 ÷ (达标+违约) |
| 预测违约 | 3 | 进度落后于时间进度 |
| 催办消息 | 14 条 | 幂等去重后 |
| 检查点 | 12 个 run | 每条监控项独立 run |
| 单测 | 17 项全绿 | 1.383s |

批量崩溃实测：3 条已超时项在第 2 条后强杀，恢复后每项催办恰好 3 条、共 9 条，状态全部为 `BREACHED`，无重复消息。

---

## 九、与原版/理想方案的差距

- 扫描由接口触发，生产环境应挂 `@Scheduled` 或消息队列分片，并限制并发；
- 催办只模拟"发送成功"，没接短信/电话网关，也没有送达回执；
- 预测违约用的是"进度 vs 时间"线性模型，未做历史速率回归；
- 单机文件存储，未做多实例抢占锁，横向扩展需要换成数据库 + 分布式锁；
- 节假日日历、按技能组差异化值班尚未实现。

## 十、许可

MIT
