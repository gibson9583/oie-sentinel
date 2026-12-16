// OIE Sentinel — channel monitoring & alerting plugin.
// Published under the terms of the Mozilla Public License 2.0.
//
// Dashboard page: KPI tiles from GET /dashboard/summary, recent problems,
// top problem channels with 1h sparklines (GET /activity/summary), a
// per-channel trend chart (GET /channels/{id}/activity, defaulted to the
// channel with the most open problems), and a collector/evaluator health
// footnote. Auto-refreshes every 30s while the
// Sentinel view is visible (gated on the session user and the current route,
// so the poll never outlives the view or resets the session timeout).
//
// plugin.jsx renders pages with no props (no onNavigate contract exists), so
// clicking a recent problem opens a read-only detail pane INLINE instead of
// switching to the Problems tab; acknowledging/resolving stays on that tab.

import { platform } from '@oie/web-shell';
import { errorModal } from '@oie/web-ui';
import {
    getDashboardSummary, getActivitySummary, getProblem, getCoreChannels,
    parseMaybeJson, errText,
} from '../api.js';
import {
    StatTile, SeverityChip, Sparkline, useApi, useUsernames, toast,
    ChannelActivityPanel, ChannelPicker, TimeRangePicker, rangeWindow, useMonitoredChannels,
    fmtAgo, fmtTime, fmtNum, SEVERITY_ORDER, SEVERITY_META, MONITOR_TYPE_META,
    isLogAlert, LOG_LABEL, dispatchOutcome,
} from '../ui.jsx';
import { MatchesPanel, matchDetailsOf } from './matches-panel.jsx';
import { LogCaptureStatus } from './log-capture-status.jsx';

const React = platform.React;

const REFRESH_MS = 30000;

// Stable identity while /core/channels loads — ChannelPicker's useApi keys off
// the prop identity, so a fresh [] per render would refetch every render.
const NO_CHANNELS = [];

const DEFAULT_CHART_RANGE = '6h';

// GET /settings is MANAGE-gated, so a VIEW-only dashboard cannot learn the
// configured collector/evaluator intervals to compute a "3x interval" lag
// threshold. Fixed thresholds derived from the server defaults instead:
// 3 x default interval + one interval of scheduling slack (collector default
// 30s -> 120s, evaluator default 60s -> 240s). Conservative for admins who
// lengthen the intervals: the pip may warn while the scheduler is healthy,
// which errs on the side of surfacing a possibly-stalled collector.
const COLLECTOR_STALE_SECONDS = 120;
const EVALUATOR_STALE_SECONDS = 240;

// Sparkline window matches the "Trend (1h)" column label.
const ACTIVITY_WINDOW_SECONDS = 3600;
const ACTIVITY_BUCKETS = 20;

/** Background polls must stop mattering the moment the user logs out or
    navigates away (PLUGINS.md: ungated polls reset the session timeout). */
function shouldPoll() {
    try {
        return !!platform.store.getState('user')
            && String(platform.router.currentPath() || '').startsWith('/sentinel');
    } catch (e) {
        return false;
    }
}

const LABEL_STYLE = {
    flex: 'none', width: 120, color: 'var(--text-dim)', fontSize: '10.5px',
    textTransform: 'uppercase', letterSpacing: '.04em', paddingTop: 2,
};

function MetaRow({ label, children }) {
    return (
        <div style={{ display: 'flex', gap: 10, padding: '2px 0' }}>
            <span style={LABEL_STYLE}>{label}</span>
            <span style={{ minWidth: 0, overflowWrap: 'anywhere' }}>{children}</span>
        </div>
    );
}

/** Collector/evaluator liveness pip: warn when the last run (or first run
    ever) is older than the fixed staleness threshold above. */
function HealthItem({ label, time, staleSeconds }) {
    const t = time ? new Date(time).getTime() : NaN;
    const stale = isNaN(t) || (Date.now() - t) > staleSeconds * 1000;
    return (
        <span className="status-cell" title={time ? fmtTime(time) : 'No run recorded yet'}>
            <span className={`pip ${stale ? 'warn' : 'ok'}`} />
            <span style={stale ? { color: 'var(--warn)' } : undefined}>
                {label} {time ? `ran ${fmtAgo(time)}` : 'has not run yet'}
            </span>
        </span>
    );
}

function HealthFootnote({ summary }) {
    return (
        <div className="sn-hint"
            style={{ display: 'flex', gap: 18, flexWrap: 'wrap', alignItems: 'center', marginTop: 12 }}>
            <HealthItem label="Collector" time={summary.lastCollectorRun}
                staleSeconds={COLLECTOR_STALE_SECONDS} />
            <HealthItem label="Evaluator" time={summary.lastEvaluatorRun}
                staleSeconds={EVALUATOR_STALE_SECONDS} />
            {/* Connector events are push-driven — silence is normal, so no pip. */}
            <span title={summary.lastConnectorEvent ? fmtTime(summary.lastConnectorEvent) : undefined}>
                Last connector event: {summary.lastConnectorEvent
                    ? fmtAgo(summary.lastConnectorEvent) : 'none observed'}
            </span>
        </div>
    );
}

/** Key/value rows for the parsed detailsJson of the alert's last value. */
function LastValue({ detailsJson }) {
    if (detailsJson == null || detailsJson === '') return null;
    const parsed = parseMaybeJson(detailsJson);
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        return (
            <div style={{ marginTop: 8 }}>
                {Object.entries(parsed).map(([k, v]) => (
                    <MetaRow key={k} label={k}>
                        <span className="mono">{v == null ? '—' : String(v)}</span>
                    </MetaRow>
                ))}
            </div>
        );
    }
    return <pre className="mono" style={{ marginTop: 8, whiteSpace: 'pre-wrap' }}>{String(parsed)}</pre>;
}

/** Read-only inline problem detail (the Problems tab owns ack/resolve). */
function ProblemInline({ problem, channelNameOf, onBack }) {
    const userNameOf = useUsernames();
    const detail = useApi(() => getProblem(problem.id), [problem.id]);
    // Re-read on the page's own cadence, so a detail the server stopped disclosing drops its matched lines.
    React.useEffect(() => {
        const id = setInterval(() => { if (shouldPoll()) detail.refreshIfIdle(); }, REFRESH_MS);
        return () => clearInterval(id);
    }, [detail.refreshIfIdle]);
    const d = detail.data?.event?.id === problem.id ? detail.data : null;
    const ev = (d && d.event) || problem;
    const dispatches = (d && d.dispatches) || [];
    const typeMeta = d && MONITOR_TYPE_META[d.monitorType];
    /* Matched lines only from a successful read of the current detail, never
       from the summary the Dashboard cached: the monitor may have stopped
       keeping them since. Until then a Log alert shows no details at all. */
    const current = d && d.event && !detail.error ? d.event : null;
    const logDetails = current ? matchDetailsOf(current, d.monitorType) : null;
    const awaitingLogDetail = !current && isLogAlert(ev);
    return (
        <div className="panel">
            <div className="panel-header">
                Problem detail
                <div className="panel-tools">
                    <button type="button" className="btn btn-sm" onClick={onBack}>Back</button>
                </div>
            </div>
            <div className="panel-body">
                <div style={{ display: 'flex', gap: 6, alignItems: 'center', flexWrap: 'wrap', marginBottom: 8 }}>
                    <SeverityChip severity={ev.severity} />
                    {ev.status === 'PROBLEM'
                        ? <span className="tag red">Problem</span>
                        : <span className="tag">Resolved</span>}
                    {ev.suppressed ? <span className="tag">Suppressed</span> : null}
                    {ev.acknowledgedBy != null ? <span className="tag accent">Acknowledged</span> : null}
                    <span className="font-semibold" style={{ minWidth: 0 }}>{ev.message}</span>
                </div>
                {detail.loading ? <div className="sn-hint">Loading detail…</div> : null}
                {detail.error ? (
                    <div style={{ color: 'var(--err)', marginBottom: 8 }}>
                        Could not load detail: {detail.error}{' '}
                        <button type="button" className="btn btn-sm" aria-label="Retry loading the problem detail"
                            onClick={detail.refresh}>
                            {detail.refreshing ? 'Retrying…' : 'Retry'}
                        </button>
                    </div>
                ) : null}
                <MetaRow label="Monitor">
                    {d ? d.monitorName : `#${ev.monitorId}`}
                    {typeMeta ? <span className="sn-hint"> ({typeMeta.label})</span> : null}
                </MetaRow>
                <MetaRow label="Channel">
                    {(d && d.channelName) || (isLogAlert(ev) ? LOG_LABEL : channelNameOf(ev.channelId))}
                </MetaRow>
                {d && d.connectorName ? <MetaRow label="Connector">{d.connectorName}</MetaRow> : null}
                <MetaRow label="Opened">{fmtTime(ev.openedTime)} ({fmtAgo(ev.openedTime)})</MetaRow>
                {ev.resolvedTime ? <MetaRow label="Resolved">{fmtTime(ev.resolvedTime)}</MetaRow> : null}
                {ev.acknowledgedBy != null ? (
                    <MetaRow label="Acknowledged">
                        by {userNameOf(ev.acknowledgedBy)} {fmtTime(ev.acknowledgedTime)}
                        {ev.ackComment ? ` — ${ev.ackComment}` : ''}
                    </MetaRow>
                ) : null}
                {logDetails ? (
                    <div style={{ marginTop: 8 }}><MatchesPanel details={logDetails} /></div>
                ) : awaitingLogDetail ? (
                    detail.error ? (
                        <div className="sn-hint" style={{ marginTop: 8 }}>
                            Matched lines are not shown because the problem could not be refreshed.
                        </div>
                    ) : null
                ) : <LastValue detailsJson={ev.detailsJson} />}
                <div style={{ marginTop: 12 }}>
                    <div style={LABEL_STYLE}>Dispatched actions</div>
                    {detail.loading ? null : dispatches.length === 0 ? (
                        <div className="sn-hint" style={{ marginTop: 4 }}>No actions dispatched for this problem.</div>
                    ) : (
                        <table className="dt" style={{ marginTop: 4 }}>
                            <thead>
                                <tr><th>Time</th><th>Action</th><th>Result</th><th>Error</th></tr>
                            </thead>
                            <tbody>
                                {dispatches.map((log) => {
                                    const out = dispatchOutcome(log);
                                    return (
                                        <tr key={log.id}>
                                            <td title={fmtTime(log.dispatchTime)}>{fmtAgo(log.dispatchTime)}</td>
                                            <td>#{log.actionId}</td>
                                            <td>
                                                <span className="status-cell">
                                                    <span className={`pip${out.sent ? ' ok' : out.failed ? ' err' : ''}`} />
                                                    {out.result}
                                                </span>
                                            </td>
                                            <td>{out.detail}</td>
                                        </tr>
                                    );
                                })}
                            </tbody>
                        </table>
                    )}
                </div>
                <div className="sn-hint" style={{ marginTop: 10 }}>
                    Acknowledge or resolve this problem from the Problems tab.
                </div>
            </div>
        </div>
    );
}

export function DashboardPage() {
    const [summary, setSummary] = React.useState(null);
    const [activity, setActivity] = React.useState({});   // channelId -> ChannelActivitySummary
    const [actError, setActError] = React.useState(null);
    const [error, setError] = React.useState(null);
    const [loading, setLoading] = React.useState(true);
    const [busy, setBusy] = React.useState(false);
    const [lastUpdated, setLastUpdated] = React.useState(null);
    const [selected, setSelected] = React.useState(null); // AlertEvent -> inline detail
    // Set by any failed refresh, cleared by a good one. The rows read before the
    // failure may be ones the user can no longer see, so they are not shown.
    const [refreshError, setRefreshError] = React.useState(null);

    // One toast per failure streak, not one per 30s tick — and 'info', never
    // 'warn': the host routes warn/error toasts to a blocking modal, which a
    // non-fatal background refresh must not open.
    const failStreakRef = React.useRef(false);
    const inFlightRef = React.useRef(false);

    // Channel names for recent problems (AlertEvent carries only channelId).
    // Fetched once — channel renames are rare and the fallback is the id.
    const channelsApi = useApi(() => getCoreChannels(), []);
    const channelNames = React.useMemo(() => {
        const map = {};
        ((summary && summary.topChannels) || []).forEach((c) => { map[c.channelId] = c.channelName; });
        (Array.isArray(channelsApi.data) ? channelsApi.data : []).forEach((c) => {
            if (c && c.channelId) map[c.channelId] = c.name;
        });
        return map;
    }, [channelsApi.data, summary]);
    const channelNameOf = (id) => channelNames[id] || id || '—';

    /* Trend chart selection. The window is recomputed only when the range key
       or a successful summary refresh changes — rangeWindow() is Date.now()
       based, and from/to are fetch deps in ChannelActivityPanel, so computing
       it inline would refetch on every render. Keying it to lastUpdated slides
       the chart forward on the same 30s cadence as the rest of the page. */
    const [chartChannel, setChartChannel] = React.useState('');
    const [chartRange, setChartRange] = React.useState(DEFAULT_CHART_RANGE);

    /* Offer only channels an enabled monitor actually covers: charting an
       unmonitored channel is the one case guaranteed to be uninteresting, and
       on a server with hundreds of channels the unfiltered list buries the
       handful being watched. Falls back to the full list when nothing would
       be left (see useMonitoredChannels). */
    const chartChannels = useMonitoredChannels(channelsApi.data);
    const chartWindow = React.useMemo(
        () => rangeWindow(chartRange),
        // eslint-disable-next-line react-hooks/exhaustive-deps
        [chartRange, lastUpdated],
    );

    /* Default to the channel with the most open problems: topChannels is
       already ranked worst-first (DashboardService ranks by open count, ties
       broken by max severity). Once only — a 30s refresh must not stomp the
       operator's own pick, and neither must clearing the picker re-seed it. */
    const chartSeededRef = React.useRef(false);
    React.useEffect(() => {
        if (chartSeededRef.current) return;
        const top = ((summary && summary.topChannels) || [])[0];
        if (top && top.channelId) {
            chartSeededRef.current = true;
            setChartChannel(top.channelId);
        }
    }, [summary]);

    // mode: 'initial' (inline error) | 'background' (toast once per streak)
    //     | 'manual' (errorModal — user pressed Refresh).
    const load = React.useCallback(async (mode) => {
        if (inFlightRef.current) return;
        inFlightRef.current = true;
        setBusy(true);
        try {
            const s = await getDashboardSummary();
            setSummary(s || null);
            setError(null);
            setRefreshError(null);
            setLastUpdated(Date.now());
            failStreakRef.current = false;
            const tops = (s && s.topChannels) || [];
            if (tops.length) {
                try {
                    const act = await getActivitySummary({
                        channelIds: tops.map((c) => c.channelId),
                        windowSeconds: ACTIVITY_WINDOW_SECONDS,
                        buckets: ACTIVITY_BUCKETS,
                    });
                    const list = Array.isArray(act) ? act : (act ? [act] : []);
                    setActivity(Object.fromEntries(list.map((a) => [a.channelId, a])));
                    setActError(null);
                } catch (e) {
                    // Non-fatal: sparklines degrade; the hint below surfaces it.
                    setActError(errText(e));
                }
            } else {
                setActivity({});
                setActError(null);
            }
        } catch (e) {
            setRefreshError(errText(e));
            if (mode === 'background') {
                if (!failStreakRef.current) toast(`Sentinel dashboard refresh failed: ${errText(e)}`, 'info');
                failStreakRef.current = true;
            } else if (mode === 'manual') {
                errorModal('Dashboard Refresh Failed', e);
            } else {
                setError(errText(e));
            }
        } finally {
            inFlightRef.current = false;
            setBusy(false);
            setLoading(false);
        }
    }, []);

    React.useEffect(() => {
        load('initial');
        const id = setInterval(() => { if (shouldPoll()) load('background'); }, REFRESH_MS);
        return () => clearInterval(id);
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, []);

    if (loading && !summary) {
        return <div className="sn-hint">Loading dashboard…</div>;
    }
    if (error && !summary) {
        return (
            <div className="panel">
                <div className="panel-body">
                    <span style={{ color: 'var(--err)' }}>Could not load the dashboard.</span>{' '}
                    <span className="text-text-dim">{error}</span>{' '}
                    <button type="button" className="btn btn-sm" aria-label="Retry loading the dashboard"
                        onClick={() => load('initial')}>Retry</button>
                </div>
            </div>
        );
    }

    const sevCounts = {};
    SEVERITY_ORDER.forEach((s) => { sevCounts[s] = 0; });
    ((summary && summary.openBySeverity) || []).forEach((c) => {
        if (c && c.severity != null) sevCounts[c.severity] = c.count;
    });
    const recent = (summary && summary.recentProblems) || [];
    const tops = (summary && summary.topChannels) || [];

    return (
        <div>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 8 }}>
                <span className="sn-hint" style={{ marginLeft: 'auto' }}>
                    {lastUpdated ? `Updated ${fmtAgo(lastUpdated)} · ` : ''}auto-refreshes every 30s
                </span>
                <button type="button" className="btn btn-sm" disabled={busy}
                    onClick={() => load('manual')}>
                    {busy ? 'Refreshing…' : 'Refresh'}
                </button>
            </div>

            <div className="sn-tiles">
                <StatTile label="Open problems" value={fmtNum(summary.openTotal)}
                    tone={summary.openTotal > 0 ? 'var(--err)' : undefined} />
                {SEVERITY_ORDER.map((s) => (
                    <StatTile key={s} label={SEVERITY_META[s].label} value={fmtNum(sevCounts[s])}
                        tone={sevCounts[s] > 0 ? SEVERITY_META[s].color : undefined} />
                ))}
                <StatTile label="Unacknowledged" value={fmtNum(summary.unacknowledged)}
                    tone={summary.unacknowledged > 0 ? 'var(--warn)' : undefined} />
                <StatTile label="Monitors enabled"
                    value={`${fmtNum(summary.monitorsEnabled)} / ${fmtNum(summary.monitorsTotal)}`} />
                <StatTile label="Channels watched" value={fmtNum(summary.channelsWatched)} />
            </div>

            {selected ? (
                <ProblemInline key={selected.id} problem={selected} channelNameOf={channelNameOf}
                    onBack={() => setSelected(null)} />
            ) : (
                <div style={{ display: 'flex', gap: 12, flexWrap: 'wrap', alignItems: 'flex-start' }}>
                    <div className="panel" style={{ flex: '2 1 460px', minWidth: 0 }}>
                        <div className="panel-header">Recent problems</div>
                        <div className="panel-body flush">
                            {refreshError ? (
                                <div style={{ padding: '8px 13px' }}>
                                    <span style={{ color: 'var(--err)' }}>Could not refresh recent problems.</span>{' '}
                                    <span className="text-text-dim">{refreshError}</span>{' '}
                                    <button type="button" className="btn btn-sm" aria-label="Retry loading the dashboard"
                                        onClick={() => load('initial')}>Retry</button>
                                </div>
                            ) : recent.length === 0 ? (
                                <div className="sn-empty">No problems recorded yet.</div>
                            ) : (
                                <table className="dt">
                                    <thead>
                                        <tr>
                                            <th>Severity</th><th>Channel</th><th>Message</th>
                                            <th>Opened</th><th></th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        {recent.map((p) => (
                                            <tr key={p.id}
                                                className={p.status === 'PROBLEM' ? 'sn-problem' : undefined}
                                                style={{ cursor: 'pointer' }}
                                                title="Show details"
                                                onClick={() => setSelected(p)}>
                                                <td><SeverityChip severity={p.severity} /></td>
                                                <td>{isLogAlert(p) ? LOG_LABEL : channelNameOf(p.channelId)}</td>
                                                <td>{p.message}</td>
                                                <td title={fmtTime(p.openedTime)}>{fmtAgo(p.openedTime)}</td>
                                                <td>
                                                    <span style={{ display: 'inline-flex', gap: 4 }}>
                                                        {p.status === 'RESOLVED'
                                                            ? <span className="tag">Resolved</span> : null}
                                                        {p.acknowledgedBy != null
                                                            ? <span className="tag accent">Ack</span> : null}
                                                        {p.suppressed
                                                            ? <span className="tag">Suppressed</span> : null}
                                                    </span>
                                                </td>
                                            </tr>
                                        ))}
                                    </tbody>
                                </table>
                            )}
                        </div>
                    </div>

                    <div className="panel" style={{ flex: '1 1 320px', minWidth: 0 }}>
                        <div className="panel-header">Top problem channels</div>
                        <div className="panel-body flush">
                            {actError ? (
                                <div className="sn-hint" style={{ padding: '8px 13px' }}>
                                    Activity unavailable: {actError}
                                </div>
                            ) : null}
                            {tops.length === 0 ? (
                                <div className="sn-empty">No channels with open problems.</div>
                            ) : (
                                <table className="dt">
                                    <thead>
                                        <tr>
                                            <th>Channel</th><th className="num">Open</th>
                                            <th>Max severity</th><th>Received (1h)</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        {tops.map((c) => (
                                            <tr key={c.channelId}>
                                                <td>{c.channelName || c.channelId}</td>
                                                <td className="num">{fmtNum(c.openCount)}</td>
                                                <td><SeverityChip severity={c.maxSeverity} /></td>
                                                <td>
                                                    <Sparkline width={110} height={24}
                                                        data={activity[c.channelId]
                                                            && activity[c.channelId].sparkline} />
                                                </td>
                                            </tr>
                                        ))}
                                    </tbody>
                                </table>
                            )}
                        </div>
                    </div>
                </div>
            )}

            {/* Outside the selected/list swap above: opening a recent problem
                inline should not take the trend chart away with it. */}
            <div style={{ marginTop: 12 }}>
                <ChannelActivityPanel
                    title="Channel trend"
                    channelId={chartChannel}
                    from={chartWindow.from}
                    to={chartWindow.to}
                    unavailable={chartChannel ? null : 'Pick a channel to chart its throughput.'}
                    hint={chartChannels.filtered
                        ? `Showing the ${chartChannels.channels.length} of ${chartChannels.total} channels covered by an enabled monitor.`
                        : null}
                    tools={(
                        <>
                            {/* Host selects are width:100%; the wrapper is what
                                keeps the picker off the rest of the header. */}
                            <span style={{ display: 'inline-block', width: 200 }}>
                                <ChannelPicker value={chartChannel} onChange={setChartChannel}
                                    channels={chartChannels.channels.length ? chartChannels.channels : NO_CHANNELS}
                                    emptyLabel="Select a channel…" />
                            </span>
                            <TimeRangePicker value={chartRange} onChange={setChartRange} />
                        </>
                    )} />
            </div>

            <HealthFootnote summary={summary} />
            {summary.logPipeline ? <LogCaptureStatus status={summary.logPipeline} /> : null}
        </div>
    );
}
