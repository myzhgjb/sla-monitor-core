/* SLA 监控与催办工作台 · 纯原生 JS，无构建、无 CDN */

const STATE_META = {
    CREATED: ['gray', '已创建'],
    MONITORING: ['blue', '监控中'],
    AT_RISK: ['amber', '预警'],
    REMINDED: ['blue', '已提醒'],
    ESCALATED: ['amber', '已升级'],
    ALERTED: ['red', '已告警'],
    MET: ['green', '已达标'],
    BREACHED: ['red', '已违约'],
    ARCHIVED: ['gray', '已归档']
};
const TIER_COLOR = { GOLD: '#d97706', SILVER: '#64748b', BRONZE: '#a16207' };
const REASONS = [
    ['DEPENDENCY', '依赖第三方'],
    ['VOLUME', '工单量过大'],
    ['NO_OWNER', '无人认领'],
    ['CUSTOMER_DELAY', '客户延迟'],
    ['OTHER', '其他']
];

const state = { dashboard: null, items: [], approvals: [] };

async function api(path, options = {}) {
    const opts = Object.assign({ headers: { 'Content-Type': 'application/json' } }, options);
    const res = await fetch(path, opts);
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch (e) { data = { message: text }; }
    if (!res.ok) throw new Error((data && data.message) || ('请求失败 ' + res.status));
    return data;
}

function toast(msg, isErr = false) {
    const el = document.getElementById('toast');
    el.textContent = msg;
    el.className = 'toast show' + (isErr ? ' err' : '');
    clearTimeout(el._timer);
    el._timer = setTimeout(() => { el.className = 'toast'; }, 3600);
}

function esc(s) {
    if (s === null || s === undefined) return '';
    return String(s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

function badge(text, color) { return `<span class="badge ${color}">${esc(text)}</span>`; }

function hhmm(iso) { return iso ? iso.replace('T', ' ').slice(11, 16) : '—'; }

function remainText(sec) {
    const s = Math.max(0, Number(sec || 0));
    if (s >= 3600) return Math.floor(s / 3600) + 'h ' + Math.floor((s % 3600) / 60) + 'm';
    return Math.floor(s / 60) + ' 分钟';
}

async function reload() {
    const [dashboard, items, approvals] = await Promise.all([
        api('/api/dashboard'), api('/api/items'), api('/api/approvals')
    ]);
    state.dashboard = dashboard;
    state.items = items;
    state.approvals = approvals;
    render();
}

function render() {
    const d = state.dashboard || {};
    const open = state.items.filter(i => ['CREATED', 'MONITORING', 'AT_RISK', 'REMINDED', 'ESCALATED', 'ALERTED'].includes(i.state));
    const kpis = [
        { label: '整体达标率', value: (d.compliancePct ?? 0) + '%', foot: '达标 ' + (d.met || 0) + ' / 违约 ' + (d.breached || 0), cls: 'good' },
        { label: '监控中', value: open.length, foot: '批量扫描逐条推进', cls: '' },
        { label: '预警与催办', value: d.atRisk || 0, foot: '三级催办：提醒/升级/告警', cls: 'warn' },
        { label: '当前违约', value: d.breached || 0, foot: '需归档并归因', cls: 'danger' },
        { label: '预测违约', value: d.predictedBreach || 0, foot: '进度落后于时间进度', cls: 'danger' }
    ];
    document.getElementById('kpis').innerHTML = kpis.map(k => `
        <div class="kpi ${k.cls}">
            <div class="label">${esc(k.label)}</div>
            <div class="value">${esc(k.value)}</div>
            <div class="foot">${esc(k.foot)}</div>
        </div>`).join('');

    document.getElementById('batchBadge').textContent = '待扫描 ' + open.length + ' 项';
    document.getElementById('cpBadge').textContent = '检查点 ' + (d.checkpointRuns || 0) + ' run';

    renderRing(d);
    renderTrend(d.trend || []);
    renderUpcoming(open);
    renderTable();
    renderApprovals();
    renderNudges(d.events || []);
    renderPolicy(d.policy || {});
}

function renderRing(d) {
    const rate = Number(d.compliancePct ?? 0);
    const color = rate >= 90 ? '#15a34a' : (rate >= 70 ? '#d97706' : '#dc2626');
    const ring = document.getElementById('ring');
    ring.style.background = `conic-gradient(${color} 0% ${rate}%, #e9eef6 ${rate}% 100%)`;
    document.getElementById('ringValue').textContent = rate + '%';

    const tiers = d.tierRates || {};
    document.getElementById('tierBars').innerHTML = ['GOLD', 'SILVER', 'BRONZE'].map(t => {
        const row = tiers[t] || { met: 0, breached: 0, rate: 100 };
        const label = { GOLD: '金卡客户', SILVER: '银卡客户', BRONZE: '铜卡客户' }[t];
        return `<div class="tier-row">
            <div class="tr-top"><b>${label}</b><span>${row.rate}%</span></div>
            <div class="track"><i style="width:${row.rate}%;background:${TIER_COLOR[t]}"></i></div>
            <div class="tr-sub">达标 ${row.met} · 违约 ${row.breached}</div>
        </div>`;
    }).join('');
}

function renderTrend(trend) {
    const box = document.getElementById('trendBox');
    if (!trend.length) { box.innerHTML = '<div class="empty">暂无趋势数据</div>'; return; }
    const W = 340, H = 160, PAD_L = 26, PAD_R = 12, PAD_T = 16, PAD_B = 26;
    const innerW = W - PAD_L - PAD_R, innerH = H - PAD_T - PAD_B;
    const xs = trend.map((p, i) => PAD_L + i * innerW / Math.max(1, trend.length - 1));
    const ys = trend.map(p => PAD_T + (1 - p.rate / 100) * innerH);
    const line = trend.map((p, i) => `${xs[i].toFixed(1)},${ys[i].toFixed(1)}`).join(' ');
    const area = `M ${xs[0].toFixed(1)},${(PAD_T + innerH).toFixed(1)} L ` + line.replace(/ /g, ' L ') +
        ` L ${xs[xs.length - 1].toFixed(1)},${(PAD_T + innerH).toFixed(1)} Z`;

    box.innerHTML = `<div class="trend"><svg viewBox="0 0 ${W} ${H}" preserveAspectRatio="none">
        ${[0, 50, 100].map(v => {
            const y = PAD_T + (1 - v / 100) * innerH;
            return `<line class="grid-line" x1="${PAD_L}" y1="${y}" x2="${W - PAD_R}" y2="${y}"/>
                    <text class="lbl" x="2" y="${y + 3}">${v}%</text>`;
        }).join('')}
        <line class="axis" x1="${PAD_L}" y1="${PAD_T + innerH}" x2="${W - PAD_R}" y2="${PAD_T + innerH}"/>
        <path class="area" d="${area}"/>
        <polyline class="line" points="${line}"/>
        ${trend.map((p, i) => `<circle class="dot" cx="${xs[i].toFixed(1)}" cy="${ys[i].toFixed(1)}" r="3"/>
            <text class="val" x="${xs[i].toFixed(1)}" y="${(ys[i] - 7).toFixed(1)}" text-anchor="middle">${p.rate}</text>
            <text class="lbl" x="${xs[i].toFixed(1)}" y="${H - 8}" text-anchor="middle">${esc(p.date)}</text>`).join('')}
    </svg></div>`;
}

function renderUpcoming(open) {
    const box = document.getElementById('upcoming');
    const list = open.slice().sort((a, b) => a.remainingSeconds - b.remainingSeconds).slice(0, 6);
    if (!list.length) { box.innerHTML = '<div class="empty">没有进行中的监控项</div>'; return; }
    box.innerHTML = list.map(i => {
        const cls = i.riskColor === 'red' ? 'red' : (i.riskColor === 'amber' ? 'amber' : '');
        const cnt = i.remainingSeconds <= 0 ? '已超时' : '剩 ' + remainText(i.remainingSeconds);
        return `<div class="upcoming-item ${cls}">
            <div class="u1">
                <b>${esc(i.customer)}</b>
                ${badge(i.tierLabel, i.tier === 'GOLD' ? 'amber' : (i.tier === 'SILVER' ? 'gray' : 'blue'))}
            </div>
            <div class="u2"><span>${esc(i.metricLabel)} · ${esc(i.owner)}</span><span class="count ${i.riskColor}">${cnt}</span></div>
            <div class="track" style="margin-top:6px"><i style="width:${i.elapsedPercent}%;background:${i.riskColor === 'red' ? '#dc2626' : (i.riskColor === 'amber' ? '#d97706' : '#2f6fed')}"></i></div>
        </div>`;
    }).join('');
}

function renderTable() {
    const box = document.getElementById('itemTable');
    if (!state.items.length) { box.innerHTML = '<div class="empty">暂无监控项，点右上角「生成演示数据」</div>'; return; }
    box.innerHTML = `<table class="items">
        <thead><tr>
            <th>客户 / 责任人</th><th>指标</th><th>等级</th><th>状态</th><th>剩余</th>
            <th>进度</th><th>操作</th>
        </tr></thead>
        <tbody>` + state.items.map(i => {
            const meta = STATE_META[i.state] || ['gray', i.state];
            const finished = i.state === 'MET' || i.state === 'ARCHIVED';
            const rowCls = finished ? '' : (i.riskColor === 'red' ? 'row-red' : (i.riskColor === 'amber' ? 'row-amber' : ''));
            const remainCell = finished ? '<span class="sub">—</span>'
                : `<span class="count ${i.riskColor}">${i.remainingSeconds <= 0 ? '超时' : remainText(i.remainingSeconds)}</span>`;
            const openItem = ['CREATED', 'MONITORING', 'AT_RISK', 'REMINDED', 'ESCALATED', 'ALERTED'].includes(i.state);
            let actions = '';
            if (openItem) {
                actions = `<button class="btn small" data-act="met" data-id="${esc(i.id)}">达标</button>
                           <button class="btn small violet" data-act="ext" data-id="${esc(i.id)}">延期</button>
                           <button class="btn small" data-act="detail" data-id="${esc(i.id)}">详情</button>`;
            } else if (i.state === 'BREACHED') {
                actions = `<select class="select" id="rs-${esc(i.id)}">${REASONS.map(r => `<option value="${r[0]}">${r[1]}</option>`).join('')}</select>
                           <button class="btn small red" data-act="archive" data-id="${esc(i.id)}">归档</button>`;
            } else if (i.state === 'MET') {
                actions = `<button class="btn small" data-act="archive" data-id="${esc(i.id)}">归档</button>`;
            } else {
                actions = `<button class="btn small" data-act="detail" data-id="${esc(i.id)}">详情</button>`;
            }
            return `<tr class="${rowCls}">
                <td><div class="cust">${esc(i.customer)}</div><div class="sub">${esc(i.owner)} · ${esc((i.dueAt || '').replace('T', ' ').slice(5, 16))}</div></td>
                <td>${esc(i.metricLabel)}<div class="sub">阈值 ${i.thresholdMinutes} 分${i.extendedMinutes ? ' + 延期 ' + i.extendedMinutes : ''}</div></td>
                <td>${badge(i.tierLabel, i.tier === 'GOLD' ? 'amber' : (i.tier === 'SILVER' ? 'gray' : 'blue'))}</td>
                <td>${badge(meta[1], meta[0])}${i.predictedBreach ? '<div class="sub" style="color:#dc2626">预测违约</div>' : ''}</td>
                <td>${remainCell}</td>
                <td class="prog"><div class="track"><i style="width:${Math.min(100, i.progressPct)}%;background:#2f6fed"></i></div><div class="sub">${i.progressPct}%</div></td>
                <td style="white-space:nowrap">${actions}</td>
            </tr>`;
        }).join('') + '</tbody></table>';

    box.querySelectorAll('button[data-act]').forEach(btn => {
        btn.addEventListener('click', async () => {
            const id = btn.dataset.id;
            try {
                if (btn.dataset.act === 'met') {
                    await api(`/api/items/${id}/met`, { method: 'POST' });
                    toast('已标记达标');
                } else if (btn.dataset.act === 'ext') {
                    await api(`/api/items/${id}/extension`, {
                        method: 'POST', body: JSON.stringify({ extraMinutes: 60, reason: '客户环境复杂，申请延期' })
                    });
                    toast('已提交延期审批');
                } else if (btn.dataset.act === 'detail') {
                    await openDrawer(id);
                    return;
                } else if (btn.dataset.act === 'archive') {
                    const sel = document.getElementById('rs-' + id);
                    const reason = sel ? sel.value : 'OTHER';
                    await api(`/api/items/${id}/archive`, {
                        method: 'POST', body: JSON.stringify({ reason, note: '按原因分类归档' })
                    });
                    toast('已归档（' + reason + '）');
                }
                await reload();
            } catch (e) { toast(e.message, true); }
        });
    });
}

function renderApprovals() {
    const box = document.getElementById('approvalBox');
    if (!state.approvals.length) {
        box.innerHTML = '<div class="empty">没有待处理的延期申请</div>';
        return;
    }
    box.innerHTML = state.approvals.map(a => `
        <div class="approval-card">
            <div class="ac-title">🔒 延期审批 ${badge('PENDING', 'amber')}</div>
            <div class="ac-sum">${esc(a.summary)}（${esc(a.approvalId)}，检查点 #${a.checkpointSeq}）</div>
            <div class="ac-actions">
                <input id="cm-${esc(a.approvalId)}" placeholder="审批意见"/>
                <button class="btn green small" data-dec="approve" data-id="${esc(a.approvalId)}">批准</button>
                <button class="btn red small" data-dec="reject" data-id="${esc(a.approvalId)}">驳回</button>
            </div>
        </div>`).join('');

    box.querySelectorAll('button[data-dec]').forEach(btn => {
        btn.addEventListener('click', async () => {
            const id = btn.dataset.id;
            const input = document.getElementById('cm-' + id);
            const comment = input ? input.value : '';
            try {
                await api(`/api/approvals/${id}/${btn.dataset.dec}`, {
                    method: 'POST', body: JSON.stringify({ operator: 'SLA 主管', comment })
                });
                await reload();
                toast(btn.dataset.dec === 'approve' ? '延期已批准，状态回到监控中' : '延期已驳回');
            } catch (e) { toast(e.message, true); }
        });
    });
}

function renderNudges(events) {
    const nudges = events.filter(e => e.step === 'nudge').slice(-12).reverse();
    const box = document.getElementById('nudgeBox');
    if (!nudges.length) { box.innerHTML = '<div class="empty">暂无催办记录</div>'; return; }
    box.innerHTML = nudges.map(e => {
        const m = /L(\d)/.exec(e.action || '');
        const lv = m ? m[1] : '1';
        return `<div class="nudge-row">
            <div class="nudge-lv l${lv}">L${lv}</div>
            <div class="nudge-detail">${esc(e.detail)}<div class="sub">${esc(e.refId)}</div></div>
            <span class="nudge-time">${hhmm(e.at)}</span>
        </div>`;
    }).join('');
}

function renderPolicy(policy) {
    const rows = Object.keys(policy).map(metric => {
        const row = policy[metric] || {};
        const label = { RESPONSE: '首次响应', RESOLVE: '问题解决', RESTORE: '服务恢复' }[metric] || metric;
        return `<tr><td><b>${esc(label)}</b></td>
            <td>${row.GOLD ?? '—'}</td><td>${row.SILVER ?? '—'}</td><td>${row.BRONZE ?? '—'}</td></tr>`;
    }).join('');
    document.getElementById('policyBox').innerHTML = `<table class="policy">
        <thead><tr><th>指标</th><th>金卡 GOLD</th><th>银卡 SILVER</th><th>铜卡 BRONZE</th></tr></thead>
        <tbody>${rows}</tbody></table>`;
}

/* ---------------- 顶栏动作 ---------------- */

document.getElementById('btnScan').addEventListener('click', async () => {
    try {
        const r = await api('/api/scan', { method: 'POST' });
        await reload();
        toast(`扫描 ${r.scanned} 项：状态变更 ${r.transitions} 次，新催办 ${r.nudges} 条`);
    } catch (e) { toast(e.message, true); }
});

document.getElementById('btnCrash').addEventListener('click', async () => {
    try {
        const r = await api('/api/crash?after=2', { method: 'POST' });
        await reload();
        if (r.crashed) {
            toast('批处理已强杀：内存上下文丢弃，检查点 ' + r.checkpointRuns + ' 个 run');
        } else {
            toast('未触发崩溃：' + (r.reason || ''));
        }
    } catch (e) { toast(e.message, true); }
});

document.getElementById('btnDemo').addEventListener('click', async () => {
    try {
        await api('/api/demo', { method: 'POST' });
        await reload();
        toast('演示数据已生成');
    } catch (e) { toast(e.message, true); }
});

document.getElementById('btnReset').addEventListener('click', async () => {
    try {
        await api('/api/reset', { method: 'POST' });
        await reload();
        toast('演示数据已重置');
    } catch (e) { toast(e.message, true); }
});

(async function boot() {
    try {
        await reload();
        if (!state.items.length) {
            await api('/api/demo', { method: 'POST' });
            await reload();
        }
        // 支持 ?focus=监控项ID 打开详情抽屉，方便演示与截图
        const focus = new URLSearchParams(location.search).get('focus');
        if (focus) {
            await openDrawer(focus);
        }
    } catch (e) {
        toast('初始化失败：' + e.message, true);
    }
})();

/* ---------------- 详情抽屉 ---------------- */

async function openDrawer(id) {
    const data = await api('/api/items/' + encodeURIComponent(id));
    const i = data.item;
    const meta = STATE_META[i.state] || ['gray', i.state];
    document.getElementById('drawerBody').innerHTML = `
        <div style="display:flex;justify-content:space-between;align-items:flex-start;gap:10px">
            <div>
                <h3 style="font-size:17px">${esc(i.customer)}</h3>
                <div class="sub" style="margin-top:4px">${esc(i.id)} · ${esc(i.owner)}</div>
            </div>
            ${badge(meta[1], meta[0])}
        </div>
        <div class="kv-grid" style="margin-top:14px">
            <div class="kv">指标 / 等级<b>${esc(i.metricLabel)} · ${esc(i.tierLabel)}</b></div>
            <div class="kv">剩余 / 阈值<b>${i.remainingSeconds <= 0 ? '已超时' : remainText(i.remainingSeconds)} / ${i.thresholdMinutes} 分</b></div>
            <div class="kv">进度 / 延期<b>${i.progressPct}% / +${i.extendedMinutes} 分</b></div>
            <div class="kv">预测违约<b>${i.predictedBreach ? '是（进度落后）' : '否'}</b></div>
        </div>
        <div class="section-title" style="margin-top:18px">催办记录（${i.nudgeCount} 条）</div>
        ${(i.reminders || []).length ? i.reminders.map(n => `
            <div class="cp-line">
                <span class="seq">L${n.level}</span>
                <span>${esc(n.label)} · ${esc(n.channel)} · 幂等键 ${esc(n.key)}…</span>
                <span class="t">${hhmm(n.at)}</span>
            </div>`).join('') : '<div class="empty">尚未进入催办阶段</div>'}
        <div class="section-title" style="margin-top:18px">检查点（${(data.checkpoints || []).length} 条）</div>
        ${(data.checkpoints || []).map(c => `
            <div class="cp-line">
                <span class="seq">#${c.seq}</span>
                <span>${esc(c.step)} ${badge(c.state, 'gray')}</span>
                <span class="t">${hhmm(c.createdAt)}</span>
            </div>`).join('')}
        <div class="section-title" style="margin-top:18px">审计</div>
        ${(data.audit || []).slice(-8).reverse().map(e => `
            <div class="cp-line"><span>${esc(e.action)}</span><span class="t">${hhmm(e.at)}</span></div>
            <div class="sub" style="margin:-2px 0 6px 34px">${esc(e.detail)}</div>`).join('')}
    `;
    document.getElementById('drawer').classList.add('show');
    document.getElementById('drawerMask').classList.add('show');
}

function closeDrawer() {
    document.getElementById('drawer').classList.remove('show');
    document.getElementById('drawerMask').classList.remove('show');
}

document.getElementById('drawerClose').addEventListener('click', closeDrawer);
document.getElementById('drawerMask').addEventListener('click', closeDrawer);
