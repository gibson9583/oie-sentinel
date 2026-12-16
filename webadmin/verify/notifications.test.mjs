// OIE Sentinel: the Notifications tab lists notifications by monitor and date
// and shows one with its matches, as text, with no acknowledge or resolve.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { load, nodes, deep, textOf, renderHtml, mountHooks, settle } from './harness.mjs';

const mod = await load('web/pages/notifications.jsx',
    'export { platform, notificationParams, NotificationTable, NotificationBody };'
    + "\nexport { getNotifications } from '../api.js';");
const React = mod.platform.React;

const HOSTILE = '<script>alert(1)</script> & <b>x</b>';
const note = {
    id: 21, monitorId: 7, kind: 'NOTIFICATION', status: 'RESOLVED', severity: 'AVERAGE', subjectType: 'SERVER',
    channelId: null, suppressed: true, message: HOSTILE, openedTime: '2026-11-21T10:00:00Z',
    detailsJson: JSON.stringify({ condition: 'EACH', count: 1, node: 'node-a',
        matches: [{ time: '2026-11-21T10:00:00Z', node: 'node-a', level: 'ERROR', logger: 'deploy', message: HOSTILE }] }),
};
const detail = { event: note, monitorName: 'Deploys', monitorType: 'LOG_EVENTS', channelName: 'Log',
    dispatches: [{ id: 1, actionId: 3, success: true, dispatchTime: '2026-11-21T10:00:01Z' }] };

const UNFILTERED = { monitorId: '', from: '', to: '' };

/* What the page's list request resolves to: the answer, tagged with the filters and page it was for. */
function answerFor(filters, page, result) {
    return { requested: JSON.stringify(mod.notificationParams(filters, page)), result };
}

/* Renders the page with its three useApi results in order: list, monitors, channels. */
function renderPage(results) {
    const queue = [...results];
    const original = React.useState;
    React.useState = (init) => [init && typeof init === 'object' && 'loading' in init ? queue.shift()
        : (typeof init === 'function' ? init() : init), () => {}];
    try {
        return nodes(mod.NotificationsPage());
    } finally {
        React.useState = original;
    }
}

test('the Notifications list filters by monitor and date and shows its detail as text, read only', async () => {
    const params = mod.notificationParams({ monitorId: '7', from: '2026-11-20', to: '2026-11-21' }, 2);
    assert.equal(params.monitorId, '7');
    assert.equal(params.from, new Date('2026-11-20T00:00:00').getTime());
    assert.equal(params.to, new Date('2026-11-21T23:59:59.999').getTime(), 'the To day is included in full');
    assert.equal(params.page, 2);
    assert.equal(params.pageSize, 25);
    assert.deepEqual(mod.notificationParams({ monitorId: '', from: '', to: '' }, 0),
        { monitorId: undefined, from: undefined, to: undefined, page: 0, pageSize: 25 });
    let asked;
    mod.platform.api.get = async (path, p) => { asked = { path, p }; return JSON.stringify({ items: [], total: 0 }); };
    await mod.getNotifications(params);
    assert.equal(asked.path, '/extensions/sentinel/notifications');
    assert.equal(asked.p.monitorId, '7');

    const monitors = [{ id: 7, name: 'Deploys', monitorType: 'LOG_EVENTS' }, { id: 8, name: 'ADT', monitorType: 'INACTIVITY' }];
    const page = renderPage([
        { data: answerFor(UNFILTERED, 0, { items: [note], total: 1 }), error: null, loading: false },
        { data: monitors, error: null, loading: false },
        { data: [], error: null, loading: false },
    ]);
    const monitorSelect = page.find((n) => n.type === 'select');
    assert.deepEqual(nodes(monitorSelect).filter((n) => n.type === 'option').map((n) => n.props.value), ['', '7'],
        'only Log monitors are offered');
    assert.equal(page.filter((n) => n.type === 'input' && n.props.type === 'date').length, 2);
    assert.equal(page.some((n) => n.type === 'button' && /Acknowledge|Resolve/.test(nodes(n.children).join(''))), false);

    let opened;
    const table = deep(mod.NotificationTable({ items: [note], monitorNames: { 7: 'Deploys' }, channelNames: {}, onOpen: (n) => { opened = n; } }));
    const row = table.find((n) => n.type === 'tr' && n.props.onClick);
    const cells = table.filter((n) => n.type === 'td').map((td) => nodes(td.children).filter((c) => typeof c === 'string').join(''));
    assert.deepEqual(cells.slice(1), ['Deploys', 'Log', HOSTILE, 'Held back']);
    row.props.onClick();
    assert.equal(opened, note);

    const body = textOf(mod.NotificationBody({ event: note, detail, label: 'Log' }));
    for (const expected of ['Deploys', '(Log lines)', 'Log', 'Held back from actions by a schedule', 'Each occurrence', 'deploy', '#3', 'Sent']) {
        assert.ok(body.includes(expected), `${expected} is shown`);
    }
    assert.doesNotMatch(body, /Acknowledge|Resolve|Server/);
    const windowNote = { ...note, detailsJson: JSON.stringify({ condition: 'AT_LEAST', count: 3, threshold: 2,
        windowSeconds: 300, lastBreach: '2026-11-21T10:00:00Z' }) };
    const windowBody = textOf(mod.NotificationBody({ event: windowNote, detail: { ...detail, event: windowNote }, label: 'Log' }));
    assert.match(windowBody, /Condition last true/);
    assert.doesNotMatch(windowBody, /counts from here/, 'a notification has nothing to clear');
    const html = renderHtml(mod, mod.NotificationBody, { event: note, detail, label: 'Log' })
        + renderHtml(mod, mod.NotificationTable, { items: [note], monitorNames: {}, channelNames: {}, onOpen: () => {} });
    assert.equal(html.includes('<script>') || html.includes('<b>x'), false, html);
    assert.equal(html.split('&lt;script&gt;alert(1)&lt;/script&gt; &amp; &lt;b&gt;x&lt;/b&gt;').length - 1, 3,
        'the message and the matched line in the detail, the message in the list');
});

test('the Notifications list pages through the results 25 at a time', () => {
    const items = (n) => Array.from({ length: n }, (_, i) => ({ ...note, id: 100 + i }));
    const state = [];
    /* Keeps the page's own state across renders; each render gets fresh list, monitors and channels results. */
    const render = (shown, total) => {
        const results = [null, { data: [], error: null, loading: false }, { data: [], error: null, loading: false }];
        let k = 0;
        const original = React.useState;
        React.useState = (init) => {
            if (init && typeof init === 'object' && 'loading' in init) {
                const next = results.shift();
                // The list's answer is for the filters and page the page holds now.
                return [next || { data: answerFor(state[0], state[1], { items: items(shown), total }), error: null,
                    loading: false }, () => {}];
            }
            const i = k++;
            if (!(i in state)) state[i] = typeof init === 'function' ? init() : init;
            return [state[i], (v) => { state[i] = typeof v === 'function' ? v(state[i]) : v; }];
        };
        try {
            return nodes(mod.NotificationsPage());
        } finally {
            React.useState = original;
        }
    };
    const button = (tree, label) => tree.find((n) => n.type === 'button' && nodes(n.children).includes(label));
    const range = (tree) => tree.find((n) => n.type === 'span' && /of \d+$/.test(nodes(n.children).join('')));

    let tree = render(25, 60);
    assert.equal(nodes(range(tree).children).join(''), '1-25 of 60');
    assert.equal(button(tree, '‹ Prev').props.disabled, true);
    assert.equal(button(tree, 'Next ›').props.disabled, false);
    button(tree, 'Next ›').props.onClick();

    tree = render(25, 60);
    assert.equal(nodes(range(tree).children).join(''), '26-50 of 60');
    assert.equal(button(tree, '‹ Prev').props.disabled, false);
    button(tree, 'Next ›').props.onClick();

    tree = render(10, 60);
    assert.equal(nodes(range(tree).children).join(''), '51-60 of 60');
    assert.equal(button(tree, 'Next ›').props.disabled, true, 'no page after the last');
    button(tree, '‹ Prev').props.onClick();
    tree = render(25, 60);
    assert.equal(nodes(range(tree).children).join(''), '26-50 of 60');

    tree.find((n) => n.type === 'select').props.onChange({ target: { value: '7' } });
    tree = render(5, 5);
    assert.equal(nodes(range(tree).children).join(''), '1-5 of 5', 'a filter change goes back to the first page');
    assert.equal(button(tree, 'Next ›').props.disabled, true);

    tree = render(0, 0);
    assert.equal(nodes(range(tree).children).join(''), '0 of 0');
});

test('a filter change that fails or is still loading leaves none of the previous rows to click', () => {
    const monitors = { data: [{ id: 7, name: 'Deploys', monitorType: 'LOG_EVENTS' }], error: null, loading: false };
    const channels = { data: [], error: null, loading: false };
    const previous = answerFor(UNFILTERED, 0, { items: [note], total: 1 });
    const original = React.useState;
    const renderWith = (filters, list) => {
        const queue = [list, monitors, channels];
        let first = true;
        React.useState = (init) => {
            if (init && typeof init === 'object' && 'loading' in init) return [queue.shift(), () => {}];
            if (first) { first = false; return [filters, () => {}]; }
            return [typeof init === 'function' ? init() : init, () => {}];
        };
        try {
            return deep(mod.NotificationsPage());
        } finally {
            React.useState = original;
        }
    };
    const rowsOf = (tree) => tree.filter((n) => n && n.type === 'tr' && n.props.onClick).length;
    assert.equal(rowsOf(renderWith(UNFILTERED, { data: previous, error: null, loading: false })), 1);

    const filtered = { monitorId: '7', from: '', to: '' };
    const failed = renderWith(filtered, { data: previous, error: 'HTTP 500 Server Error', loading: false });
    assert.equal(rowsOf(failed), 0, 'the previous filter\'s rows are gone');
    assert.ok(nodes(failed).includes('HTTP 500 Server Error'));
    assert.equal(nodes(failed).some((n) => typeof n === 'string' && /of 1$/.test(n)), false, 'and so is its count');

    const loading = renderWith(filtered, { data: previous, error: null, loading: true });
    assert.equal(rowsOf(loading), 0, 'nor while the new filter is loading');
    assert.ok(nodes(loading).includes('Loading notifications…'));

    const refreshing = renderWith(UNFILTERED, { data: previous, error: null, loading: true });
    assert.equal(rowsOf(refreshing), 1, 'a refresh of the same filter keeps its rows');
});

for (const label of ['Retry', 'Refresh']) {
    test(`${label} restores the monitor filter after a failed lookup without hiding the notification list`, async () => {
        const get = mod.platform.api.get;
        let reads = 0;
        mod.platform.api.get = async (path) => {
            if (path.endsWith('/monitors')) {
                if (++reads === 1) throw new Error('HTTP 503');
                return [{ id: 7, name: 'Deploys', monitorType: 'LOG_EVENTS' }];
            }
            if (path.endsWith('/notifications')) return { items: [note], total: 1 };
            return [];
        };
        const view = mountHooks(mod, mod.NotificationsPage);
        try {
            view.render();
            await settle();
            const failed = view.render();
            assert.match(textOf(failed), /Could not load the monitor filter/);
            assert.match(textOf(failed), /HTTP 503/);
            assert.equal(failed.find((n) => n?.type === 'select').props.disabled, true);
            assert.ok(failed.some((n) => n?.type === 'tr' && n.props.onClick));
            failed.find((n) => n?.type === 'button' && textOf(n) === label).props.onClick();
            view.render();
            await settle();
            const restored = view.render();
            assert.equal(reads, 2);
            assert.equal(restored.find((n) => n?.type === 'select').props.disabled, false);
            assert.doesNotMatch(textOf(restored), /Could not load the monitor filter/);
            assert.ok(restored.some((n) => n?.type === 'option' && n.props.value === '7' && textOf(n) === 'Deploys'));
        } finally {
            view.unmount();
            mod.platform.api.get = get;
        }
    });

    test(`${label} keeps failed notification rows hidden until a fresh list arrives`, async () => {
        const previous = { ...note, message: 'Previous notification' };
        const fresh = { ...note, id: note.id + 1, message: 'New notification' };
        const result = (item) => JSON.stringify({ items: [item], total: 1 });
        const get = mod.platform.api.get;
        let answer = async () => result(previous);
        mod.platform.api.get = (path) => path.endsWith('/notifications') ? answer() : Promise.resolve([]);
        const view = mountHooks(mod, mod.NotificationsPage);
        const button = (tree, text) => tree.find((node) => node?.type === 'button' && textOf(node) === text);
        const rows = (tree) => tree.filter((node) => node?.type === 'tr' && node.props.onClick);
        try {
            view.render();
            await settle();
            const loaded = view.render();
            assert.equal(rows(loaded).length, 1);

            let reject;
            answer = () => new Promise((_, rejectRead) => { reject = rejectRead; });
            button(loaded, 'Refresh').props.onClick();
            view.render();
            await settle();
            assert.equal(rows(view.render()).length, 1, 'the same filters keep their rows before a failure');
            reject(new Error('HTTP 403 Forbidden'));
            await settle();
            const failed = view.render();
            assert.match(textOf(failed), /Could not load notifications/);
            assert.equal(rows(failed).length, 0);

            let deliver;
            answer = () => new Promise((resolve) => { deliver = resolve; });
            button(failed, label).props.onClick();
            view.render();
            await settle();
            const pending = view.render();
            assert.equal(rows(pending).length, 0);
            assert.doesNotMatch(textOf(pending), /Previous notification|1-1 of 1/);

            deliver(result(fresh));
            await settle();
            const recovered = view.render();
            assert.equal(rows(recovered).length, 1);
            assert.match(textOf(recovered), /New notification/);
            assert.doesNotMatch(textOf(recovered), /Previous notification/);
        } finally {
            view.unmount();
            mod.platform.api.get = get;
        }
    });
}

for (const [before, after, page, lastPage] of [[45, 25, 1, 0], [75, 50, 2, 1], [45, 0, 1, 0]]) {
    test(`a refresh moves to page ${lastPage + 1} when retention reduces notifications from ${before} to ${after}`,
        async () => {
            const result = (total, index) => {
                const start = index * 25;
                const size = Math.max(0, Math.min(total - start, 25));
                const items = Array.from({ length: size }, (_, i) => ({ ...note, id: start + i + 1 }));
                return JSON.stringify({ items, total });
            };
            const get = mod.platform.api.get;
            const requested = [];
            let pruned = false;
            let deliver;
            mod.platform.api.get = async (path, params) => {
                if (!path.endsWith('/notifications')) return [];
                requested.push(params.page);
                if (pruned && params.page === lastPage) return new Promise((resolve) => { deliver = resolve; });
                return result(pruned ? after : before, params.page);
            };
            const view = mountHooks(mod, mod.NotificationsPage);
            const button = (tree, label) => tree.find((node) => node?.type === 'button' && textOf(node) === label);
            try {
                view.render();
                await settle();
                for (let index = 0; index < page; index++) {
                    button(view.render(), 'Next ›').props.onClick();
                    view.render();
                    await settle();
                }
                pruned = true;
                button(view.render(), 'Refresh').props.onClick();
                view.render();
                await settle();
                const pending = textOf(view.render());
                assert.match(pending, /Loading notifications/);
                assert.doesNotMatch(pending, /No notifications|\d+-\d+ of \d+/);
                view.render();
                await settle();
                assert.deepEqual(requested.slice(-2), [page, lastPage]);
                assert.equal(typeof deliver, 'function');
                assert.doesNotMatch(textOf(view.render()), /No notifications|\d+-\d+ of \d+/);

                deliver(result(after, lastPage));
                await settle();
                const loaded = textOf(view.render());
                if (after === 0) {
                    assert.match(loaded, /No notifications/);
                    assert.match(loaded, /0 of 0/);
                } else {
                    assert.match(loaded, new RegExp(`${lastPage * 25 + 1}-${after} of ${after}`));
                }
            } finally {
                view.unmount();
                mod.platform.api.get = get;
            }
        });
}
