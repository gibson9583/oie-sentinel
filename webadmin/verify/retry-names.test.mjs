// OIE Sentinel: each Retry button says what it retries, and no two buttons on one
// page share an accessible name. The visible text stays "Retry".
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { load, deep, textOf } from './harness.mjs';

const problems = await load('web/pages/problems.jsx', 'export { platform, ProblemDetailPane };');
const dashboard = await load('web/pages/dashboard.jsx', 'export { platform, ProblemInline };');
const notifications = await load('web/pages/notifications.jsx', 'export { platform, NotificationDetail };');

const FAILED_API = { data: null, error: 'HTTP 500 Server Error', loading: false };
const LOADED_API = { data: [], error: null, loading: false };

/* Calls `render` with useState answering `own` (by call order, for the component's own states) and
   the given result for every useApi state. */
function withState(mod, own, api, render) {
    const React = mod.platform.React;
    const original = React.useState;
    let i = 0;
    React.useState = (init) => {
        if (init && typeof init === 'object' && 'loading' in init) return [api, () => {}];
        const k = i++;
        return [k in own ? own[k] : (typeof init === 'function' ? init() : init), () => {}];
    };
    try { return deep(render()); } finally { React.useState = original; }
}
const retries = (tree) => tree.filter((n) => n && n.type === 'button' && textOf(n) === 'Retry')
    .map((n) => n.props['aria-label']);

function unique(names, expected) {
    assert.deepEqual([...names].sort(), [...expected].sort());
    assert.equal(new Set(names).size, names.length, 'no two names alike');
}

test('Problems: the list Retry and the detail Retry have their own names', () => {
    const list = withState(problems, { 3: { items: [], total: 0 }, 4: 'HTTP 500 Server Error' }, LOADED_API,
        () => problems.ProblemsPage());
    assert.deepEqual(retries(list), ['Retry loading problems']);
    const detail = withState(problems, { 2: 'HTTP 500 Server Error' }, LOADED_API, // 0 is useUsernames's tick, 1 the detail
        () => problems.ProblemDetailPane({ id: 31, onBack: () => {}, onChanged: () => {} }));
    assert.deepEqual(retries(detail), ['Retry loading the problem detail']);
    unique([...retries(list), ...retries(detail)], ['Retry loading problems', 'Retry loading the problem detail']);
});

test('Dashboard: the page Retry and the inline detail Retry have their own names', () => {
    const page = withState(dashboard, { 3: 'HTTP 500 Server Error', 4: false }, LOADED_API,
        () => dashboard.DashboardPage());
    assert.deepEqual(retries(page), ['Retry loading the dashboard']);
    const problem = { id: 31, monitorId: 7, status: 'PROBLEM', severity: 'HIGH', subjectType: 'SERVER', message: 'm' };
    const inline = withState(dashboard, {}, FAILED_API,
        () => dashboard.ProblemInline({ problem, channelNameOf: () => '?', onBack: () => {} }));
    assert.deepEqual(retries(inline), ['Retry loading the problem detail']);
    unique([...retries(page), ...retries(inline)], ['Retry loading the dashboard', 'Retry loading the problem detail']);
});

test('Notifications: the monitor filter, list and detail Retry buttons have distinct names', () => {
    const list = withState(notifications, {}, FAILED_API, () => notifications.NotificationsPage());
    const listNames = ['Retry loading the monitor filter', 'Retry loading notifications'];
    assert.deepEqual(retries(list), listNames);
    const note = { id: 21, monitorId: 7, kind: 'NOTIFICATION', severity: 'AVERAGE', subjectType: 'SERVER', message: 'm' };
    const detail = withState(notifications, {}, FAILED_API,
        () => notifications.NotificationDetail({ item: note, label: 'Log', onBack: () => {} }));
    assert.deepEqual(retries(detail), ['Retry loading the notification']);
    unique([...retries(list), ...retries(detail)], [...listNames, 'Retry loading the notification']);
});

const history = await load('web/pages/monitor-history.jsx', 'export { platform };');

test('Monitor editor: the history Retry names what it retries', () => {
    const panel = withState(history, {}, FAILED_API, () => history.MonitorHistoryPanel({ monitorId: 7 }));
    assert.deepEqual(retries(panel), ['Retry loading the history']);
});

const ui = await load('web/ui.jsx', 'export { platform };');

test('Monitor editor: a picker\'s Retry names its list, apart from the history Retry', () => {
    const pickers = [['Channel', ui.ChannelPicker], ['Channel group', ui.ChannelGroupPicker],
        ['Channel tag', ui.TagPicker]].map(([label, Picker]) =>
        retries(withState(ui, {}, FAILED_API, () => Picker({ value: '', onChange() {}, ariaLabel: label }))));
    assert.deepEqual(pickers, [['Retry loading the channel list'], ['Retry loading the channel group list'],
        ['Retry loading the channel tag list']]);
    const panel = withState(history, {}, FAILED_API, () => history.MonitorHistoryPanel({ monitorId: 7 }));
    unique([...pickers.flat(), ...retries(panel)], ['Retry loading the channel list',
        'Retry loading the channel group list', 'Retry loading the channel tag list', 'Retry loading the history']);
});
