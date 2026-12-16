// OIE Sentinel: the action editor says where Log alerts go, next to the conditions.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { load, textOf } from './harness.mjs';

const mod = await load('web/pages/actions.jsx', 'export { platform, ActionEditor };');

test('the conditions hint says Log alerts reach only actions that name Log', () => {
    const shown = textOf(mod.ActionEditor({ action: null, actions: [], manage: true, onClose: () => {}, onSaved: () => {} }));
    assert.ok(shown.includes(mod.LOG_ROUTING_HINT), shown);
    assert.match(mod.LOG_ROUTING_HINT, /Monitor type = Log lines or a Log monitor condition/);
    assert.match(shown, /every channel event its mode covers/);
    assert.match(shown, /A Log problem reaches it only if its conditions name Log/);
});

test('the escalation hint says which conditions a target is held to, for each kind of problem', () => {
    const shown = textOf(mod.ActionEditor({ action: null, actions: [], manage: true, onClose: () => {}, onSaved: () => {} }));
    assert.ok(shown.includes('A disabled target never fires. A channel problem reaches the target whatever the '
        + 'target\'s own conditions say. A Log problem reaches it only if its conditions name Log, and the chain '
        + 'stops at the first target that doesn\'t. The target\'s own storm control limits apply.'), shown);
    assert.equal(shown.includes('whatever its own conditions say, under'), false, 'not the old blanket rule');
});

test('a target deleted since, stored as the negative of its id, still shows as deleted', () => {
    const action = { id: 4, name: 'Pager', enabled: true, actionType: 'EMAIL', operationMode: 'BOTH',
        conditionJson: '[]', configJson: '{"to":"a@example.test"}', escalateAfterSeconds: 300, escalateToActionId: -12 };
    const shown = textOf(mod.ActionEditor({ action, actions: [action], manage: true, onClose: () => {}, onSaved: () => {} }));
    assert.match(shown, /#12 — action no longer exists/);
    assert.match(shown, /The selected action was deleted/);
});
