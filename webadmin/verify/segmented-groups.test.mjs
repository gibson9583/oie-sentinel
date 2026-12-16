// OIE Sentinel: the monitor editor's Scope buttons and the alerting history's range
// buttons say which one is selected (aria-pressed) and sit in a named group.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { load, deep, textOf } from './harness.mjs';

const editor = await load('web/pages/monitor-editor.jsx', 'export { platform, ScopeField };');
const history = await load('web/pages/monitor-history.jsx', 'export { platform };');

/* The group around the buttons whose text is in `labels`, and those buttons. */
function groupOf(tree, labels) {
    const buttons = tree.filter((n) => n && n.type === 'button' && labels.includes(textOf(n)));
    const group = tree.find((n) => n && n.props && n.props.role === 'group'
        && buttons.every((b) => deep(n).includes(b)));
    return { group, buttons };
}

test('the Scope buttons are a labelled group and mark the selected scope', () => {
    const props = { idp: 'x', kind: 'CHANNEL', scopeType: 'GROUP', scopeId: '', setScopeType: () => {}, setScopeId: () => {},
        channels: [], groups: [], tags: [] };
    const tree = deep(editor.ScopeField(props));
    const { group, buttons } = groupOf(tree, ['All channels', 'Channel group', 'Channel tag', 'Single channel']);
    assert.ok(buttons.length === 4, buttons.map((b) => textOf(b)).join());
    assert.ok(group, 'a role=group around the buttons');
    assert.equal(group.props['aria-label'], 'Scope');
    const pressed = buttons.filter((b) => b.props['aria-pressed'] === true).map((b) => textOf(b));
    assert.deepEqual(pressed, ['Channel group']);
    assert.ok(buttons.every((b) => typeof b.props['aria-pressed'] === 'boolean'), 'every button states true or false');
});

test('the history range buttons are a labelled group and mark the selected range', () => {
    const tree = deep(history.MonitorHistoryPanel({ monitorId: 3, notifications: false }));
    const buttons = tree.filter((n) => n && n.type === 'button');
    const group = tree.find((n) => n && n.props && n.props.role === 'group');
    assert.ok(group, 'a role=group around the buttons');
    assert.equal(group.props['aria-label'], 'History range');
    const inGroup = buttons.filter((b) => deep(group).includes(b));
    assert.ok(inGroup.length >= 2, 'the range buttons are inside it');
    assert.equal(inGroup.filter((b) => b.props['aria-pressed'] === true).length, 1, 'exactly one is pressed');
    assert.ok(inGroup.every((b) => typeof b.props['aria-pressed'] === 'boolean'));
});
