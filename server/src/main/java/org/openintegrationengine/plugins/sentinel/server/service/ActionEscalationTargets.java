/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.openintegrationengine.plugins.sentinel.server.db.ActionRepository;
import org.openintegrationengine.plugins.sentinel.server.db.AlertLifecycleTransaction;
import org.openintegrationengine.plugins.sentinel.shared.model.Action;

/**
 * Keeps each positive escalation target pointing at an action that exists.
 * Deleting an action sets every escalation to it to the deleted id's
 * negative ({@code ActionRepository.deleteAction}), which the editor shows
 * as a deleted target and the dispatcher never sends to. Sentinel 1.2.2
 * deleted an action with a plain DELETE, so an engine upgraded from it can
 * hold a positive target no action has, and a save of that action is
 * refused until its escalation is cleared. At start the plugin sets each
 * such target the same way. Each changed action is audited.
 *
 * <p>Each action is changed in its own transaction: its row is locked and
 * read again, and only its target is changed, and only if no action has
 * that id then.</p>
 */
public final class ActionEscalationTargets {

    private static final Logger log = LoggerFactory.getLogger(ActionEscalationTargets.class);

    private ActionEscalationTargets() {
    }

    /**
     * At start: sets every positive escalation target no action has to its negative.
     *
     * @return how many actions changed
     */
    public static int reconcile() {
        List<Action> actions = ActionRepository.listActions(null);
        Set<Integer> existing = new HashSet<>();
        for (Action action : actions) {
            existing.add(action.getId());
        }
        int changed = 0;
        for (Action listed : actions) {
            Integer target = listed.getEscalateToActionId();
            if (target == null || target <= 0 || existing.contains(target)) {
                continue;
            }
            boolean[] marked = {false};
            AlertLifecycleTransaction.execute(afterCommit -> {
                ActionRepository.lockAction(listed.getId());
                Action action = ActionRepository.getAction(listed.getId());
                Integer current = action == null ? null : action.getEscalateToActionId();
                if (current == null || current <= 0 || ActionRepository.getAction(current) != null) {
                    return; // deleted, changed or found meanwhile
                }
                action.setEscalateToActionId(-current);
                ActionRepository.updateAction(action);
                Action gone = new Action();
                gone.setId(current);
                afterCommit.add(() -> SentinelAuditLog.actionEscalationTargetDeleted(
                        ActionMonitorReferences.SYSTEM_USER, action, gone));
                marked[0] = true;
            });
            if (marked[0]) {
                changed++;
            }
        }
        if (changed > 0) {
            log.warn("Marked the escalation target of {} Sentinel action(s) as deleted: no action has its id", changed);
        }
        return changed;
    }
}
