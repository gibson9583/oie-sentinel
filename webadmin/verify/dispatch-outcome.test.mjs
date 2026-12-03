// OIE Sentinel: every dispatch table shows a row as Sent or Failed, with a
// failure's own message.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { load, deep, textOf } from './harness.mjs';

const notifications = await load('web/pages/notifications.jsx', 'export { platform, NotificationBody };');
const problems = await load('web/pages/problems.jsx', 'export { platform, ProblemDetailPane };');
const dashboard = await load('web/pages/dashboard.jsx', 'export { platform, ProblemInline };');

const REAL_ERROR = 'HTTP 500 from the webhook';
const dispatches = [
    { id: 1, actionId: 3, success: true, dispatchTime: '2026-11-21T10:00:01Z' },
    { id: 3, actionId: 5, success: false, dispatchTime: '2026-11-21T10:00:03Z', errorMessage: REAL_ERROR },
];
const event = {
    id: 21, monitorId: 7, kind: 'PROBLEM', status: 'PROBLEM', severity: 'HIGH', subjectType: 'SERVER',
    channelId: null, message: 'Matching ERROR log line', openedTime: '2026-11-21T10:00:00Z', detailsJson: null,
};
const detail = { event, monitorName: 'Errors', monitorType: 'LOG_EVENTS', channelName: 'Log', dispatches };

/* The text of the row for one action, and the class names of its cells. */
function rowOf(tree, actionId) {
    const row = tree.find((n) => n && n.type === 'tr' && new RegExp(`#\\s*${actionId}\\b`).test(textOf(n)));
    assert.ok(row, `a row for action #${actionId}`);
    return { text: textOf(row), classes: deep(row).map((n) => String((n && n.props && n.props.className) || '')).join(' ') };
}

function check(tree) {
    assert.match(rowOf(tree, 3).text, /Sent/);
    const failed = rowOf(tree, 5);
    assert.match(failed.text, /Failed/);
    assert.ok(failed.text.includes(REAL_ERROR), 'a real failure keeps its message');
}

test('the Notifications detail shows every dispatch as sent or failed', () => {
    check(deep(notifications.NotificationBody({ event, detail, label: 'Log' })));
});

test('the Problems detail shows every dispatch as sent or failed', () => {
    const React = problems.platform.React;
    const original = React.useState;
    let nulls = 0;
    React.useState = (init) => [init && typeof init === 'object' && 'loading' in init
        ? { data: [], error: null, loading: false }
        : init === null && nulls++ === 0 ? detail : (typeof init === 'function' ? init() : init), () => {}];
    try {
        check(deep(problems.ProblemDetailPane({ id: 21, onBack: () => {}, onChanged: () => {} })));
    } finally {
        React.useState = original;
    }
});

test('the Dashboard problem detail shows every dispatch as sent or failed', () => {
    const React = dashboard.platform.React;
    const queue = [{ data: [], error: null, loading: false }, { data: detail, error: null, loading: false }];
    const original = React.useState;
    React.useState = (init) => [init && typeof init === 'object' && 'loading' in init ? queue.shift()
        : (typeof init === 'function' ? init() : init), () => {}];
    try {
        check(deep(dashboard.ProblemInline({ problem: event, channelNameOf: () => '?', onBack: () => {} })));
    } finally {
        React.useState = original;
    }
});
