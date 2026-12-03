// OIE Sentinel: every form control in the monitor editor has an accessible
// name (a label tied to it, a label around it, or an aria-label), the ids are
// unique within one editor and differ between editors, and the Notifications
// monitor filter is named.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { load, nodes, deep } from './harness.mjs';

const mod = await load('web/pages/monitors.jsx', 'export { platform };'
    + "\nexport { MonitorEditor } from './monitor-editor.jsx';"
    + "\nexport { ChannelPicker, ChannelGroupPicker, TagPicker } from '../ui.jsx';");
const notifications = await load('web/pages/notifications.jsx', 'export { platform };');
const React = mod.platform.React;

const CONTROLS = ['select', 'input', 'textarea'];
const base = { channels: [], groups: [], tags: [], manage: true, onClose: () => {}, onChanged: () => {}, monitors: [] };
const monitorOf = (monitorType, extra) => ({ id: 3, name: 'M', monitorType, scopeType: 'ALL', enabled: true,
    severity: 'HIGH', configJson: '{}', ...extra });

/* The editor rendered with useId answering from a counter, so two editors differ as in the host. */
let issued = 0;
function render(monitor, mount = mod, component = mod.MonitorEditor, props = { ...base, monitor }) {
    const original = mount.platform.React.useId;
    mount.platform.React.useId = () => `:r${++issued}:`;
    try {
        return deep(component(props));
    } finally {
        mount.platform.React.useId = original;
    }
}

/* Every control of the tree that has no accessible name, described for the failure message. */
function unnamed(tree) {
    const labels = tree.filter((n) => n && n.type === 'label');
    const tied = new Set(labels.map((l) => l.props.htmlFor).filter(Boolean));
    const wrapped = new Set(labels.flatMap((l) => deep(l.children)));
    return tree.filter((n) => n && CONTROLS.includes(n.type) && n.props.type !== 'hidden')
        .filter((c) => !(c.props['aria-label'] || wrapped.has(c) || (c.props.id && tied.has(c.props.id))))
        .map((c) => `${c.type}${c.props.type ? `[${c.props.type}]` : ''} id=${c.props.id}`);
}

const ids = (tree) => tree.filter((n) => n && CONTROLS.includes(n.type) && n.props.id).map((n) => n.props.id);
const targets = (tree) => tree.filter((n) => n && n.type === 'label' && n.props.htmlFor).map((n) => n.props.htmlFor);

const CHANNEL_TYPES = ['INACTIVITY', 'LOW_VOLUME', 'ANOMALY', 'CONNECTION_STATUS', 'ERROR_RATE', 'QUEUE_DEPTH',
    'CHANNEL_STATE'];

for (const [name, monitor] of [
    ['a new monitor', null],
    ...CHANNEL_TYPES.map((t) => [`a ${t} monitor`, monitorOf(t, { scopeType: 'CHANNEL', scopeId: 'c1' })]),
    ['a group scoped monitor', monitorOf('INACTIVITY', { scopeType: 'GROUP', scopeId: 'g1' })],
    ['a tag scoped monitor', monitorOf('INACTIVITY', { scopeType: 'TAG', scopeId: 't1' })],
    ['a Log monitor', monitorOf('LOG_EVENTS')],
    ['a Log monitor sending problems that clear by timeout', monitorOf('LOG_EVENTS', { configJson: JSON.stringify({
        condition: 'AT_LEAST', outcome: 'PROBLEM', clearMode: 'TIMEOUT', clearAfterSeconds: 60 }) })],
]) {
    test(`every control of the editor for ${name} has an accessible name and a unique id`, () => {
        const tree = render(monitor);
        assert.ok(ids(tree).length > 3, 'the editor has controls');
        assert.deepEqual(unnamed(tree), []);
        const all = ids(tree);
        assert.equal(new Set(all).size, all.length, `ids are unique: ${all.join(' ')}`);
        for (const target of targets(tree)) assert.ok(all.includes(target), `a control has the id ${target}`);
    });
}

test('two editors get different ids, Log fields included', () => {
    for (const monitorType of ['INACTIVITY', 'LOG_EVENTS']) {
        const first = ids(render(monitorOf(monitorType)));
        const second = ids(render(monitorOf(monitorType)));
        assert.ok(first.length > 3);
        assert.equal(first.filter((id) => second.includes(id)).length, 0, `${monitorType}: no id is shared`);
    }
});

test('the pickers name themselves while loading and once loaded', () => {
    for (const picker of [mod.ChannelPicker, mod.ChannelGroupPicker, mod.TagPicker]) {
        const loading = deep(picker({ value: '', onChange: () => {}, ariaLabel: 'Pick one' }));
        assert.deepEqual([...new Set(loading.filter((n) => n && n.type === 'select').map((n) => n.props['aria-label']))],
            ['Pick one']);
        const original = React.useState;
        React.useState = (init) => [init && typeof init === 'object' && 'loading' in init
            ? { data: [], error: null, loading: false } : init, () => {}];
        try {
            const loaded = deep(picker({ value: '', onChange: () => {}, ariaLabel: 'Pick one' }));
            assert.deepEqual([...new Set(loaded.filter((n) => n && n.type === 'select').map((n) => n.props['aria-label']))],
                ['Pick one']);
        } finally {
            React.useState = original;
        }
    }
});

test('the Notifications monitor filter has an accessible name', () => {
    const nr = notifications.platform.React;
    const original = nr.useState;
    nr.useState = (init) => [init && typeof init === 'object' && 'loading' in init
        ? { data: null, error: null, loading: false } : (typeof init === 'function' ? init() : init), () => {}];
    try {
        const tree = deep(notifications.NotificationsPage());
        const selects = tree.filter((n) => n && n.type === 'select');
        assert.ok(selects.length >= 1);
        assert.deepEqual(unnamed(tree), []);
        assert.ok(selects.some((s) => s.props['aria-label'] === 'Monitor'));
    } finally {
        nr.useState = original;
    }
});
