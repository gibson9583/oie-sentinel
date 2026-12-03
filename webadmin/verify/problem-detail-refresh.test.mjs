// OIE Sentinel: the Problems detail shows matched lines and the Acknowledge and
// Resolve buttons only from a successful current read. A refresh that fails
// (403 or 404 after the user's access changed) shows the error and neither.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { load, deep, textOf } from './harness.mjs';

const mod = await load('web/pages/problems.jsx', 'export { platform, ProblemDetailPane };');
const React = mod.platform.React;

const LINE = 'ORA-00942 on the ADT feed';
const event = {
    id: 31, monitorId: 7, kind: 'PROBLEM', status: 'PROBLEM', severity: 'HIGH', subjectType: 'SERVER', channelId: null,
    message: '1 matching log line', openedTime: '2026-11-21T10:00:00Z',
    detailsJson: JSON.stringify({ condition: 'AT_LEAST', count: 1, threshold: 1, windowSeconds: 300,
        matches: [{ time: '2026-11-21T10:00:00Z', node: 'node-a', level: 'ERROR', logger: 'db', message: LINE }] }),
};
const detail = { event, monitorName: 'Errors', monitorType: 'LOG_EVENTS', channelName: 'Log', dispatches: [] };

/* Renders the pane holding `held` as its detail and `error` as its error. */
function render(held, error) {
    const original = React.useState;
    const own = [held, error];
    React.useState = (init) => [init && typeof init === 'object' && 'loading' in init
        ? { data: [], error: null, loading: false }
        : init === null && own.length ? own.shift() : (typeof init === 'function' ? init() : init), () => {}];
    try {
        const tree = deep(mod.ProblemDetailPane({ id: 31, onBack: () => {}, onChanged: () => {} }));
        const buttons = tree.filter((n) => n && n.type === 'button').map((n) => textOf(n));
        return { shown: textOf(tree), buttons };
    } finally {
        React.useState = original;
    }
}

test('a successful read shows the matched lines and the Acknowledge and Resolve buttons', () => {
    const { shown, buttons } = render(detail, null);
    assert.ok(shown.includes(LINE), shown);
    assert.ok(buttons.includes('Acknowledge'), buttons.join());
    assert.ok(buttons.includes('Resolve'), buttons.join());
});

for (const status of ['HTTP 403 Forbidden', 'HTTP 404 Not Found']) {
    test(`a failed refresh (${status}) shows the error, no matched lines and no action buttons`, () => {
        const { shown, buttons } = render(detail, status);
        assert.ok(shown.includes(status), shown);
        assert.equal(shown.includes(LINE), false, 'no matched lines');
        assert.equal(buttons.includes('Acknowledge'), false);
        assert.equal(buttons.includes('Resolve'), false);
    });
}
