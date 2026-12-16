// OIE Sentinel: after a refresh fails, the Problems page withdraws an open bulk
// Acknowledge or Resolve dialog and sends nothing, and the Dashboard stops showing
// the recent problems it read before the failure. Both show the error with Retry.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { load, deep, textOf, mountHooks, settle } from './harness.mjs';

const problems = await load('web/pages/problems.jsx',
    "import { DataTable } from '@oie/web-ui'; export { platform, DataTable };");
const dashboard = await load('web/pages/dashboard.jsx', 'export { platform };');

const fakeHost = { appendChild() {}, replaceChildren() {} };
/* The hook runner has no DOM: give the table host the element the effect appends to. */
const withHost = (component) => () => {
    const tree = component();
    deep(tree).forEach((n) => { if (n && n.props && n.props.ref && !n.props.ref.current) n.props.ref.current = fakeHost; });
    return tree;
};

/* One scenario's host: GET answers `list` (or a failure once `fail` is set), POSTs and 30s timers are recorded. */
function host(mod, answer) {
    const state = { fail: false, posts: [], timers: [] };
    const saved = { get: mod.platform.api.get, post: mod.platform.api.post, store: mod.platform.store.getState,
        setInterval: globalThis.setInterval, clearInterval: globalThis.clearInterval };
    mod.platform.api.get = async (path) => {
        if (state.fail) throw new Error('HTTP 403 Forbidden');
        return answer(path);
    };
    mod.platform.api.post = async (path) => { state.posts.push(`POST ${path}`); return {}; };
    mod.platform.store.getState = () => ({ id: 1 });
    globalThis.__sentinelRouter.path = '/sentinel/problems';
    globalThis.setInterval = (fn, ms) => { const t = { fn, ms, cleared: false }; state.timers.push(t); return t; };
    globalThis.clearInterval = (t) => { if (t) t.cleared = true; };
    state.poll = () => state.timers.filter((t) => t.ms === 30000 && !t.cleared)[0].fn();
    state.restore = () => {
        mod.platform.api.get = saved.get; mod.platform.api.post = saved.post; mod.platform.store.getState = saved.store;
        globalThis.setInterval = saved.setInterval; globalThis.clearInterval = saved.clearInterval;
        globalThis.__sentinelRouter.path = '/';
    };
    return state;
}
const buttons = (tree) => tree.filter((n) => n && n.type === 'button');
const button = (tree, label) => buttons(tree).find((n) => textOf(n) === label);

/* Opens the page with two selected rows, then runs `act` on its bulk button's dialog. */
async function bulkScenario(label, failBeforeConfirm) {
    const list = { items: [{ id: 1 }, { id: 2 }], total: 2 };
    const h = host(problems, (path) => (/\/problems$/.test(path) ? list : []));
    const proto = problems.DataTable.prototype;
    const savedRows = proto.selectedRows;
    proto.selectedRows = () => list.items;
    proto.render = () => {};
    const dialogs = [];
    globalThis.__sentinelModal = (opts) => { const m = { opts, closed: false, close() { m.closed = true; } }; dialogs.push(m); return m; };
    const view = mountHooks(problems, withHost(() => problems.ProblemsPage()));
    try {
        view.render();
        await new Promise((r) => setTimeout(r, 30));
        view.render();
        await settle();
        const tree = view.render();
        const bulk = button(tree, label);
        assert.ok(bulk, buttons(tree).map((n) => textOf(n)).join());
        bulk.props.onClick();
        assert.equal(dialogs.length, 1, 'the confirmation is open');
        if (failBeforeConfirm) {
            h.fail = true;
            h.poll();
            await settle();
            const failed = view.render();
            assert.equal(button(failed, label), undefined, 'the bulk button is not offered');
            assert.ok(textOf(failed).includes('Could not load problems.'), textOf(failed));
        }
        dialogs[0].opts.buttons[1].onClick();
        await settle();
        return { dialogs, posts: h.posts };
    } finally {
        delete globalThis.__sentinelModal;
        proto.selectedRows = savedRows;
        delete proto.render;
        view.unmount();
        h.restore();
    }
}

test('a bulk Acknowledge dialog open when a refresh fails is withdrawn and sends nothing', async () => {
    const { dialogs, posts } = await bulkScenario('Acknowledge 2 selected', true);
    assert.ok(dialogs[0].closed, 'the dialog was closed');
    assert.deepEqual(posts, []);
});

test('a bulk Resolve dialog open when a refresh fails is withdrawn and sends nothing', async () => {
    const { dialogs, posts } = await bulkScenario('Resolve 2 selected', true);
    assert.ok(dialogs[0].closed, 'the dialog was closed');
    assert.deepEqual(posts, []);
});

test('a confirmed bulk Acknowledge and Resolve on a current list still send (control)', async () => {
    const ack = await bulkScenario('Acknowledge 2 selected', false);
    assert.deepEqual(ack.posts, ['POST /extensions/sentinel/problems/_bulkAcknowledge']);
    const res = await bulkScenario('Resolve 2 selected', false);
    assert.deepEqual(res.posts, ['POST /extensions/sentinel/problems/_bulkResolve']);
});

const ROW = 'ORA-00942 recent problem row';
const summary = {
    openTotal: 1, openBySeverity: [], unacknowledged: 1, monitorsEnabled: 1, monitorsTotal: 1, channelsWatched: 0,
    topChannels: [],
    recentProblems: [{ id: 5, monitorId: 7, kind: 'PROBLEM', status: 'PROBLEM', severity: 'HIGH', subjectType: 'SERVER',
        channelId: null, message: ROW, openedTime: '2026-11-21T10:00:00Z' }],
};

test('the Dashboard hides its recent problems after a failed background refresh and shows Retry', async () => {
    const h = host(dashboard, (path) => (/dashboard\/summary$/.test(path) ? summary : []));
    const view = mountHooks(dashboard, () => dashboard.DashboardPage());
    try {
        view.render();
        await settle();
        const loaded = view.render();
        assert.ok(textOf(loaded).includes(ROW), 'control: the row shows after the first read');
        assert.equal(button(loaded, 'Retry'), undefined, 'control: no Retry while the read is good');
        h.fail = true;
        h.poll();
        await settle();
        const failed = view.render();
        const shown = textOf(failed);
        assert.equal(shown.includes(ROW), false, shown);
        assert.ok(shown.includes('Could not refresh recent problems.'), shown);
        assert.ok(shown.includes('HTTP 403 Forbidden'), shown);
        assert.ok(button(failed, 'Retry'), 'Retry is offered');
        // A good read brings the rows back.
        h.fail = false;
        button(failed, 'Retry').props.onClick();
        await settle();
        assert.ok(textOf(view.render()).includes(ROW), 'the rows return after a good read');
    } finally {
        view.unmount();
        h.restore();
    }
});
