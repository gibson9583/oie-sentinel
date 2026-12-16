// OIE Sentinel: when a background refresh of the Problems list fails, the rows,
// the pager and the bulk Acknowledge and Resolve buttons go away and the error
// shows with Retry, as on the Notifications list. A selection never stays
// actionable on rows that could not be refreshed.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { load, deep, textOf } from './harness.mjs';

const mod = await load('web/pages/problems.jsx', 'export { platform };');
const platform = mod.platform;
const React = platform.React;

const DATA = { items: [{ id: 1 }, { id: 2 }], total: 2 };
// ProblemsPage's own useState calls, in order: filters, page, sort, data, error, loading, selCount, detailId.
const OWN = 8;

/* Renders the page holding `own` as its first eight states. */
function render(own) {
    const original = React.useState;
    let i = 0;
    React.useState = (init) => {
        if (init && typeof init === 'object' && 'loading' in init) return [{ data: [], error: null, loading: false }, () => {}];
        const k = i++;
        return [k < OWN && k in own ? own[k] : (typeof init === 'function' ? init() : init), () => {}];
    };
    try {
        return deep(mod.ProblemsPage());
    } finally {
        React.useState = original;
    }
}
const labels = (tree) => tree.filter((n) => n && n.type === 'button').map((n) => textOf(n));
const tableHost = (tree) => tree.find((n) => n && n.type === 'div' && n.props.onClickCapture);

test('a list that failed to refresh shows the error and Retry, no rows, no pager and no bulk buttons', () => {
    const tree = render({ 3: DATA, 4: 'HTTP 500 Server Error', 6: 2 });
    const shown = textOf(tree);
    assert.ok(shown.includes('Could not load problems.'), shown);
    assert.ok(shown.includes('HTTP 500 Server Error'), shown);
    assert.ok(labels(tree).includes('Retry'), labels(tree).join());
    assert.equal(labels(tree).some((l) => /selected$/.test(l)), false, labels(tree).join());
    assert.equal(tableHost(tree).props.style.display, 'none', 'the table is hidden');
    assert.equal(labels(tree).some((l) => /Next/.test(l)), false, 'no pager');
    assert.equal(shown.includes('2 selected'), false, 'no selection count');
});

test('a list that loaded shows the rows, the pager and the bulk buttons for a selection (control)', () => {
    const tree = render({ 3: DATA, 4: null, 6: 2 });
    assert.ok(labels(tree).includes('Acknowledge 2 selected'), labels(tree).join());
    assert.ok(labels(tree).includes('Resolve 2 selected'), labels(tree).join());
    assert.notEqual(tableHost(tree).props.style.display, 'none');
    assert.ok(labels(tree).some((l) => /Next/.test(l)), 'the pager is shown');
});

test('a failed background poll sets the list error', async () => {
    const calls = [];
    const original = { state: React.useState, effect: React.useEffect, interval: globalThis.setInterval };
    const store = platform.store.getState;
    const get = platform.api.get;
    const setters = {};
    let i = 0;
    React.useState = (init) => {
        if (init && typeof init === 'object' && 'loading' in init) return [{ data: [], error: null, loading: false }, () => {}];
        const k = i++;
        return [typeof init === 'function' ? init() : init, (v) => { setters[k] = v; }];
    };
    React.useEffect = (fn) => { calls.push(fn); };
    let tick = null;
    globalThis.setInterval = (fn) => { tick = fn; return 0; };
    platform.store.getState = () => ({ id: 1 });
    platform.api.get = async () => { throw new Error('HTTP 500 Server Error'); };
    try {
        mod.ProblemsPage();
        // Mount without the first load: only the poll should be able to set the error.
        const realTimeout = globalThis.setTimeout;
        globalThis.setTimeout = () => 0;
        try {
            calls.forEach((fn) => { try { fn(); } catch (e) { /* the table host effect needs a DOM */ } });
        } finally {
            globalThis.setTimeout = realTimeout;
        }
        assert.ok(tick, 'the poll interval was started');
        // The harness's router stub path decides the gate.
        globalThis.__sentinelRouter.path = '/sentinel/problems';
        tick();
        await new Promise((r) => setTimeout(r, 20));
        assert.equal(setters[4], 'HTTP 500 Server Error', 'setError got the refresh failure');
    } finally {
        React.useState = original.state;
        React.useEffect = original.effect;
        globalThis.setInterval = original.interval;
        platform.store.getState = store;
        platform.api.get = get;
        globalThis.__sentinelRouter.path = '/';
    }
});
