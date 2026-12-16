// OIE Sentinel: the Problems detail, the Dashboard's inline problem detail and the
// Notifications detail all re-read their problem every 30 seconds while the
// Sentinel view is open, and stop on unmount. A re-read that fails (403 or 404
// after the user's access changed) drops the matched lines, and in the Problems
// detail also the Acknowledge and Resolve buttons and any pending confirmation.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { load, textOf, mountHooks, settle } from './harness.mjs';

const problems = await load('web/pages/problems.jsx', 'export { platform, ProblemDetailPane };');
const dashboard = await load('web/pages/dashboard.jsx', 'export { platform, ProblemInline };');
const notifications = await load('web/pages/notifications.jsx', 'export { platform, NotificationDetail };');

const LINE = 'ORA-00942 on the ADT feed';
const event = (extra) => ({
    id: 31, monitorId: 7, kind: 'PROBLEM', status: 'PROBLEM', severity: 'HIGH', subjectType: 'SERVER', channelId: null,
    message: '1 matching log line', openedTime: '2026-11-21T10:00:00Z',
    detailsJson: JSON.stringify({ condition: 'AT_LEAST', count: 1, threshold: 1, windowSeconds: 300,
        matches: [{ time: '2026-11-21T10:00:00Z', node: 'node-a', level: 'ERROR', logger: 'db', message: LINE }] }),
    ...extra,
});
const detail = (ev) => ({ event: ev, monitorName: 'Errors', monitorType: 'LOG_EVENTS', channelName: 'Log', dispatches: [] });

/* One scenario's host: the api answers the detail until `fail` is set, the poll timers are recorded. */
function host(mod, ev) {
    const state = { fail: false, respond: null, requests: [], timers: [] };
    const saved = { get: mod.platform.api.get, post: mod.platform.api.post, store: mod.platform.store.getState,
        setInterval: globalThis.setInterval, clearInterval: globalThis.clearInterval };
    mod.platform.api.get = async (path) => {
        state.requests.push(`GET ${path}`);
        if (path.endsWith('/core/users')) return [];
        if (state.respond) return state.respond(path);
        if (state.fail) throw new Error('HTTP 403 Forbidden');
        return detail(ev);
    };
    mod.platform.api.post = async (path) => { state.requests.push(`POST ${path}`); return {}; };
    mod.platform.store.getState = () => ({ id: 1 });
    globalThis.__sentinelRouter.path = '/sentinel/problems';
    globalThis.setInterval = (fn, ms) => { const t = { fn, ms, cleared: false }; state.timers.push(t); return t; };
    globalThis.clearInterval = (t) => { if (t) t.cleared = true; };
    state.restore = () => {
        mod.platform.api.get = saved.get; mod.platform.api.post = saved.post; mod.platform.store.getState = saved.store;
        globalThis.setInterval = saved.setInterval; globalThis.clearInterval = saved.clearInterval;
        globalThis.__sentinelRouter.path = '/';
    };
    state.polls = () => state.timers.filter((t) => t.ms === 30000 && !t.cleared);
    state.detailReads = () => state.requests.filter((r) => /GET .*\/problems\/31$/.test(r)).length;
    return state;
}
const buttons = (tree) => tree.filter((n) => n && n.type === 'button').map((n) => textOf(n));

/* While a retry is in flight its button says so. */
function assertRetrying(view) {
    const retry = view.find((n) => n?.type === 'button' && /^Retry/.test(textOf(n)));
    assert.equal(textOf(retry), 'Retrying…');
}

const NOTE_HINT = 'Matched lines are not shown because the notification could not be refreshed.';
const PROBLEM_HINT = 'Matched lines are not shown because the problem could not be refreshed.';

/* Opens a detail, lets it load, then fails one poll tick. */
async function failedRefresh(mod, component, props, ev) {
    const h = host(mod, ev);
    const view = mountHooks(mod, component);
    try {
        view.render(props);
        await settle();
        const loaded = view.render(props);
        const reads = h.detailReads();
        assert.ok(textOf(loaded).includes(LINE), 'control: the lines show after the first read');
        assert.equal(h.polls().length, 1, 'one 30s poll is running');
        h.fail = true;
        h.polls()[0].fn();
        view.render(props); // the tick re-runs the read
        await settle();
        const failed = view.render(props);
        assert.equal(h.detailReads(), reads + 1, 'the poll read the detail again');
        let deliver;
        mod.platform.api.get = () => new Promise((resolve) => { deliver = resolve; });
        failed.find((n) => n?.type === 'button' && textOf(n) === 'Retry').props.onClick();
        view.render(props);
        await settle();
        assert.equal(typeof deliver, 'function');
        const pending = view.render(props);

        const freshDetails = JSON.parse(ev.detailsJson);
        freshDetails.matches[0].message = 'A fresh match';
        deliver(detail({ ...ev, detailsJson: JSON.stringify(freshDetails) }));
        await settle();
        const recovered = textOf(view.render(props));
        assert.match(recovered, /A fresh match/);
        assert.doesNotMatch(recovered, /HTTP 403 Forbidden/);
        assert.equal(recovered.includes(LINE), false);
        view.unmount();
        assert.equal(h.polls().length, 0, 'the poll stops on unmount');
        return { failed, pending };
    } finally {
        view.unmount();
        h.restore();
    }
}

test('the Dashboard inline detail re-reads on a poll and drops the matched lines when the re-read fails', async () => {
    const { failed, pending } = await failedRefresh(dashboard, dashboard.ProblemInline,
        { problem: event(), channelNameOf: () => '?', onBack: () => {} }, event());
    assertRetrying(pending);
    for (const view of [failed, pending]) {
        const shown = textOf(view);
        assert.equal(shown.includes(LINE), false, shown);
        assert.ok(shown.includes(PROBLEM_HINT), shown);
        assert.ok(shown.includes('HTTP 403 Forbidden'), shown);
    }
});

test('the Notifications detail re-reads on a poll and drops the matched lines when the re-read fails', async () => {
    const note = event({ id: 31, kind: 'NOTIFICATION', status: 'RESOLVED' });
    const { failed, pending } = await failedRefresh(notifications, notifications.NotificationDetail,
        { item: note, label: 'Log', onBack: () => {} }, note);
    assertRetrying(pending);
    for (const view of [failed, pending]) {
        const shown = textOf(view);
        assert.equal(shown.includes(LINE), false, shown);
        assert.ok(shown.includes(NOTE_HINT), shown);
        assert.match(shown, /Dispatch history is unavailable/);
        assert.doesNotMatch(shown, /No actions were dispatched/);
        assert.ok(shown.includes('HTTP 403 Forbidden'), shown);
    }
});

const notification = (overrides) => event({ kind: 'NOTIFICATION', status: 'RESOLVED', ...overrides });
const detailViews = [
    ['Dashboard', dashboard, dashboard.ProblemInline,
        (ev) => ({ problem: ev, channelNameOf: () => '?', onBack: () => {} }), event],
    ['Notifications', notifications, notifications.NotificationDetail,
        (ev) => ({ item: ev, label: 'Log', onBack: () => {} }), notification],
    ['Problems', problems, problems.ProblemDetailPane,
        (ev) => ({ id: ev.id, onBack: () => {}, onChanged: () => {} }), event],
];

for (const [name, mod, component, propsFor, makeEvent] of detailViews) {
    test(`${name} slow initial and background detail reads finish despite repeated poll ticks`, async () => {
        const ev = makeEvent();
        const props = propsFor(ev);
        const h = host(mod, ev);
        const view = mountHooks(mod, component);
        const pending = [];
        h.respond = () => new Promise((resolve) => pending.push(resolve));
        try {
            view.render(props);
            await settle();
            const poll = h.polls()[0].fn;
            const firePoll = async () => {
                poll();
                view.render(props);
                await settle();
            };

            await firePoll();
            await firePoll();
            assert.equal(h.detailReads(), 1, 'polling waits for the initial request');
            pending.shift()(detail(ev));
            await settle();
            assert.match(textOf(view.render(props)), /ORA-00942 on the ADT feed/);

            await firePoll();
            await firePoll();
            await firePoll();
            assert.equal(h.detailReads(), 2, 'polling waits for the current background request');
            pending.shift()(detail({ ...ev, detailsJson: '{"count":1}' }));
            await settle();
            assert.doesNotMatch(textOf(view.render(props)), /ORA-00942 on the ADT feed/,
                'the successful slow response removes matches that are no longer disclosed');
            await firePoll();
            assert.equal(h.detailReads(), 3, 'polling resumes when the request settles');
            view.unmount();
            pending.shift()(detail(ev));
            await settle();
            poll();
            await settle();
            assert.equal(h.detailReads(), 3, 'a retired timer cannot fetch again');
        } finally {
            view.unmount();
            h.restore();
        }
    });

    test(`${name} never displays a previous item's matches after changing the selected item`, async () => {
        const ev = makeEvent();
        const next = makeEvent({ id: 32, detailsJson: '{"count":0}' });
        const h = host(mod, ev);
        const view = mountHooks(mod, component);
        const pending = [];
        try {
            view.render(propsFor(ev));
            await settle();
            assert.match(textOf(view.render(propsFor(ev))), /ORA-00942 on the ADT feed/);
            h.respond = () => new Promise((resolve) => pending.push(resolve));
            h.polls()[0].fn();
            view.render(propsFor(ev));
            await settle();
            assert.doesNotMatch(textOf(view.render(propsFor(next))), /ORA-00942 on the ADT feed/,
                'changing items hides the previous detail immediately');
            await settle();
            assert.equal(pending.length, 2, 'the new item starts its own request');
            pending[1](detail(next));
            pending[0](detail(ev));
            await settle();
            assert.doesNotMatch(textOf(view.render(propsFor(next))), /ORA-00942 on the ADT feed/,
                'an obsolete response cannot replace the current result');
        } finally {
            view.unmount();
            h.restore();
        }
    });

    test(`${name} manual retry supersedes an in-flight background retry`, async () => {
        const ev = makeEvent();
        const props = propsFor(ev);
        const h = host(mod, ev);
        const view = mountHooks(mod, component);
        const pending = [];
        try {
            h.fail = true;
            view.render(props);
            await settle();
            h.respond = () => new Promise((resolve) => pending.push(resolve));
            h.polls()[0].fn();
            view.render(props);
            await settle();
            view.render(props).find((n) => n?.type === 'button' && /^Retry/.test(textOf(n))).props.onClick();
            view.render(props);
            await settle();
            assert.equal(pending.length, 2, 'the manual retry starts immediately');
            pending[1](detail({ ...ev, detailsJson: '{"count":1}' }));
            pending[0](detail(ev));
            await settle();
            assert.doesNotMatch(textOf(view.render(props)), /ORA-00942 on the ADT feed/,
                'the superseded response cannot restore old matches');
        } finally {
            view.unmount();
            h.restore();
        }
    });
}

test('a poll stops reading when the view is not the Sentinel view', async () => {
    const h = host(notifications, event());
    const view = mountHooks(notifications, notifications.NotificationDetail);
    try {
        const props = { item: event(), label: 'Log', onBack: () => {} };
        view.render(props);
        await settle();
        const reads = h.detailReads();
        globalThis.__sentinelRouter.path = '/dashboard';
        h.polls()[0].fn();
        view.render(props);
        await settle();
        assert.equal(h.detailReads(), reads, 'no read off the Sentinel view');
    } finally {
        view.unmount();
        h.restore();
    }
});

test('a pending Acknowledge is cancelled when the detail refresh fails, and no request is sent', async () => {
    const h = host(problems, event());
    const view = mountHooks(problems, problems.ProblemDetailPane);
    const dialogs = [];
    globalThis.__sentinelModal = (opts) => { const m = { opts, closed: false, close() { m.closed = true; } }; dialogs.push(m); return m; };
    const props = { id: 31, onBack: () => {}, onChanged: () => {} };
    try {
        view.render(props);
        await settle();
        const tree = view.render(props);
        const ack = tree.find((n) => n && n.type === 'button' && textOf(n) === 'Acknowledge');
        assert.ok(ack, buttons(tree).join());
        ack.props.onClick();
        assert.equal(dialogs.length, 1, 'the confirmation is open');
        h.fail = true;
        h.polls()[0].fn();
        await settle();
        const failed = view.render(props);
        assert.equal(buttons(failed).includes('Acknowledge'), false);
        assert.ok(dialogs[0].closed, 'the confirmation was closed');
        // A confirm click that still arrives sends nothing.
        dialogs[0].opts.buttons[1].onClick();
        await settle();
        assert.deepEqual(h.requests.filter((r) => r.startsWith('POST')), [], h.requests.join());
    } finally {
        delete globalThis.__sentinelModal;
        view.unmount();
        h.restore();
    }
});

test('a pending Resolve is cancelled the same way', async () => {
    const h = host(problems, event());
    const view = mountHooks(problems, problems.ProblemDetailPane);
    const dialogs = [];
    globalThis.__sentinelModal = (opts) => { const m = { opts, closed: false, close() { m.closed = true; } }; dialogs.push(m); return m; };
    const props = { id: 31, onBack: () => {}, onChanged: () => {} };
    try {
        view.render(props);
        await settle();
        view.render(props).find((n) => n && n.type === 'button' && textOf(n) === 'Resolve').props.onClick();
        assert.equal(dialogs.length, 1);
        h.fail = true;
        h.polls()[0].fn();
        await settle();
        view.render(props);
        assert.ok(dialogs[0].closed, 'the confirmation was closed');
        dialogs[0].opts.buttons[1].onClick();
        await settle();
        assert.deepEqual(h.requests.filter((r) => r.startsWith('POST')), [], h.requests.join());
    } finally {
        delete globalThis.__sentinelModal;
        view.unmount();
        h.restore();
    }
});

test('a confirmed Acknowledge on a current detail still sends its request (control)', async () => {
    const h = host(problems, event());
    const view = mountHooks(problems, problems.ProblemDetailPane);
    const dialogs = [];
    globalThis.__sentinelModal = (opts) => { const m = { opts, close() {} }; dialogs.push(m); return m; };
    const props = { id: 31, onBack: () => {}, onChanged: () => {} };
    try {
        view.render(props);
        await settle();
        view.render(props).find((n) => n && n.type === 'button' && textOf(n) === 'Acknowledge').props.onClick();
        dialogs[0].opts.buttons[1].onClick();
        await settle();
        assert.deepEqual(h.requests.filter((r) => r.startsWith('POST')), ['POST /extensions/sentinel/problems/31/_acknowledge']);
    } finally {
        delete globalThis.__sentinelModal;
        view.unmount();
        h.restore();
    }
});
