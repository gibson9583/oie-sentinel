// OIE Sentinel: the Dashboard's problem detail shows matched lines only from a
// successful read of the current detail, never from its cached summary, as the
// Notifications view does.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { load, textOf } from './harness.mjs';

const mod = await load('web/pages/dashboard.jsx', 'export { platform, ProblemInline };');
const React = mod.platform.React;

const LINE = 'ORA-00942 on the ADT feed';
const details = (withLine) => JSON.stringify({ condition: 'AT_LEAST', count: 1, threshold: 1, windowSeconds: 300,
    ...(withLine ? { matches: [{ time: '2026-11-21T10:00:00Z', node: 'node-a', level: 'ERROR', logger: 'db',
        message: LINE }] } : {}) });
const cached = {
    id: 31, monitorId: 7, kind: 'PROBLEM', status: 'PROBLEM', severity: 'HIGH', subjectType: 'SERVER', channelId: null,
    message: '1 matching log line in the last 300s (at least 1)', openedTime: '2026-11-21T10:00:00Z',
    detailsJson: details(true),
};

/* Renders the detail with its two useApi results in order: the user names, then the problem. */
function renderDetail(result) {
    const queue = [{ data: [], error: null, loading: false }, result];
    const original = React.useState;
    React.useState = (init) => [init && typeof init === 'object' && 'loading' in init ? queue.shift()
        : (typeof init === 'function' ? init() : init), () => {}];
    try {
        return textOf(mod.ProblemInline({ problem: cached, channelNameOf: () => '?', onBack: () => {} }));
    } finally {
        React.useState = original;
    }
}

test('a failed or pending detail read shows none of the cached summary\'s matched lines', () => {
    const failed = renderDetail({ data: null, error: 'HTTP 404 Not Found', loading: false });
    assert.ok(failed.includes('Could not load detail'), failed);
    assert.ok(failed.includes('HTTP 404 Not Found'), failed);
    assert.equal(failed.includes(LINE), false, failed);

    const loading = renderDetail({ data: null, error: null, loading: true });
    assert.equal(loading.includes(LINE), false, 'nor while the detail is still loading');
});

test('the current detail decides: its lines are shown, and none once the monitor stopped keeping them', () => {
    const detail = (event) => ({ data: { event, monitorName: 'Errors', monitorType: 'LOG_EVENTS', channelName: 'Log',
        dispatches: [] }, error: null, loading: false });
    assert.ok(renderDetail(detail(cached)).includes(LINE), 'the detail\'s own matched lines are shown');
    const stripped = renderDetail(detail({ ...cached, detailsJson: details(false) }));
    assert.equal(stripped.includes(LINE), false, stripped);
    assert.match(stripped, /At least 1/, 'the Matches panel is still there');
});
