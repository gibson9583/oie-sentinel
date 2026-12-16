// OIE Sentinel: a notification row is a plain table row that opens on click;
// a button in its first cell is the keyboard's way in, with a visible focus.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { load, nodes } from './harness.mjs';

const mod = await load('web/pages/notifications.jsx',
    'export { platform, NotificationTable };');
const dir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

const LINE = 'ORA-00942 on the ADT feed';
const note = {
    id: 21, monitorId: 7, kind: 'NOTIFICATION', status: 'RESOLVED', severity: 'AVERAGE', subjectType: 'SERVER',
    channelId: null, suppressed: false, message: 'Matching ERROR log line from db', openedTime: '2026-11-21T10:00:00Z',
    detailsJson: JSON.stringify({ condition: 'EACH', count: 1, node: 'node-a',
        matches: [{ time: '2026-11-21T10:00:00Z', node: 'node-a', level: 'ERROR', logger: 'db', message: LINE }] }),
};

test('a notification row stays a table row, and a button in its first cell opens it', async () => {
    const opened = [];
    const table = nodes(mod.NotificationTable({ items: [note], monitorNames: { 7: 'Deploys' }, channelNames: {},
        onOpen: (n) => opened.push(n) }));
    const row = table.find((n) => n.type === 'tr' && n.props.onClick);
    for (const prop of ['role', 'tabIndex', 'onKeyDown', 'aria-label']) {
        assert.equal(row.props[prop], undefined, `the row has no ${prop}, so its cells stay in the table`);
    }
    assert.match(String(row.props.className), /\bsn-row-link\b/);
    row.props.onClick();
    assert.deepEqual(opened, [note], 'a click on the row opens it');

    const cells = nodes(row.children).filter((n) => n && n.type === 'td');
    const buttons = nodes(cells[0].children).filter((n) => n && n.type === 'button');
    assert.equal(buttons.length, 1, 'one button, in the first cell');
    const button = buttons[0];
    assert.equal(button.props.type, 'button', 'a real button: Tab reaches it, Enter and Space press it');
    assert.match(button.props['aria-label'], /^Show details of the notification at .+ from Deploys$/);
    let stopped = 0;
    button.props.onClick({ stopPropagation: () => { stopped += 1; } });
    assert.deepEqual(opened, [note, note]);
    assert.equal(stopped, 1, 'the row does not open it a second time');

    const css = await readFile(path.join(dir, 'web/plugin.jsx'), 'utf8');
    assert.match(css, /\.sn-cell-link:focus-visible\s*\{[^}]*outline/, 'the focused button is visibly marked');
});
