/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.service;

import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.IntPredicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.openintegrationengine.plugins.sentinel.server.alert.ActionConditions;
import org.openintegrationengine.plugins.sentinel.server.db.ActionRepository;
import org.openintegrationengine.plugins.sentinel.server.db.AlertLifecycleTransaction;
import org.openintegrationengine.plugins.sentinel.server.db.MonitorRepository;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.shared.model.Action;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;

/**
 * Keeps the monitor ids in action conditions pointing at monitors that exist.
 * Some databases hand a deleted row's id to the next row inserted (MySQL
 * before 8 and older MariaDB, after a restart), so an id left behind by a
 * deleted channel monitor could later name a new Log monitor, and the action
 * would start receiving Log alerts nobody chose for it. Deleting a monitor
 * removes its id from every action, and the plugin's start removes any id no
 * monitor has, in case a delete stopped part way. Each changed action is
 * audited.
 *
 * <p>Not handled: if the database restarts after a monitor's delete and
 * before this cleanup finishes, MySQL before 8 can give the deleted id to a
 * new monitor first. The start's cleanup then finds a monitor with that id
 * and keeps the reference, which from then on names the new monitor.</p>
 *
 * <p>Each action is changed in its own transaction: its row is locked and
 * read again, and only its condition is changed, so an edit committed
 * meanwhile is kept, and an id is removed only if it is still gone then.</p>
 *
 * <p>Removing an id never widens an action. In an {@code IN} list the id is
 * dropped, and a list left empty matches nothing. An {@code =} row naming it
 * becomes an empty {@code IN} list, which matches nothing either. A {@code
 * !=} row naming it matched every monitor that exists, so it goes. Rows are
 * read by {@link ActionConditions}, as the dispatcher reads them.</p>
 */
public final class ActionMonitorReferences {

    private static final Logger log = LoggerFactory.getLogger(ActionMonitorReferences.class);

    /** The user an audit entry names for a change the plugin made on its own. */
    static final int SYSTEM_USER = 0;

    private ActionMonitorReferences() {
    }

    /** After a monitor is deleted: removes its id from every action, audited as the deleting user. */
    public static void removeMonitor(int monitorId, int userId) {
        rewriteAll(id -> id == monitorId, id -> id == monitorId, userId);
    }

    /** At start: removes every monitor id no monitor has. @return how many actions changed */
    public static int reconcile() {
        Set<Integer> existing = new HashSet<>();
        for (Monitor monitor : MonitorRepository.listMonitors(null, null, null, null)) {
            if (monitor.getId() != null) {
                existing.add(monitor.getId());
            }
        }
        // The list says which actions to look at; under each action's lock an
        // id counts as gone only if no monitor has it then.
        int changed = rewriteAll(id -> !existing.contains(id), id -> MonitorRepository.getMonitor(id) == null,
                SYSTEM_USER);
        if (changed > 0) {
            log.warn("Removed monitor ids that no monitor has from the conditions of {} Sentinel action(s)", changed);
        }
        return changed;
    }

    /**
     * @param candidate which ids make an action worth locking, from the list read
     * @param gone      which ids go, decided under the action's lock
     */
    private static int rewriteAll(IntPredicate candidate, IntPredicate gone, int userId) {
        int changed = 0;
        for (Action listed : ActionRepository.listActions(null)) {
            if (withoutMonitors(listed.getConditionJson(), candidate, new TreeSet<>()) == listed.getConditionJson()) {
                continue;
            }
            boolean[] rewrote = {false};
            AlertLifecycleTransaction.execute(afterCommit -> {
                ActionRepository.lockAction(listed.getId());
                Action action = ActionRepository.getAction(listed.getId());
                if (action == null) {
                    return; // deleted meanwhile
                }
                Set<Integer> removed = new TreeSet<>();
                String rewritten = withoutMonitors(action.getConditionJson(), gone, removed);
                if (removed.isEmpty()) {
                    return;
                }
                action.setConditionJson(rewritten);
                ActionRepository.updateAction(action);
                afterCommit.add(() -> SentinelAuditLog.actionMonitorReferencesRemoved(userId, action, removed));
                rewrote[0] = true;
            });
            if (rewrote[0]) {
                changed++;
            }
        }
        return changed;
    }

    /**
     * The condition without the monitor ids {@code gone} accepts; see the
     * class comment. Returns the text unchanged when nothing was removed.
     *
     * @param removed receives each id removed
     */
    static String withoutMonitors(String conditionJson, IntPredicate gone, Set<Integer> removed) {
        if (ActionConditions.of(conditionJson).shape() != ActionConditions.Shape.ROWS) {
            return conditionJson;
        }
        ArrayNode rows;
        try {
            rows = (ArrayNode) Json.mapper().readTree(conditionJson);
        } catch (Exception unreadable) {
            return conditionJson;
        }
        int before = removed.size();
        for (Iterator<JsonNode> it = rows.iterator(); it.hasNext(); ) {
            JsonNode node = it.next();
            ActionConditions.Row row = ActionConditions.row(node);
            if (row.field() != ActionConditions.Field.MONITOR) {
                continue;
            }
            switch (row.operator()) {
                case EQ:
                    if (isGone(row.single(), gone, removed)) {
                        ((ObjectNode) node).put("operator", "IN");
                        ((ObjectNode) node).putArray("value");
                    }
                    break;
                case NE:
                    if (isGone(row.single(), gone, removed)) {
                        it.remove();
                    }
                    break;
                case IN:
                    JsonNode value = node.get("value");
                    if (value != null && value.isArray()) {
                        for (Iterator<JsonNode> values = value.iterator(); values.hasNext(); ) {
                            if (isGone(ActionConditions.text(values.next()), gone, removed)) {
                                values.remove();
                            }
                        }
                    } else if (isGone(row.single(), gone, removed)) {
                        ((ObjectNode) node).putArray("value");
                    }
                    break;
                default:
                    break;
            }
        }
        return removed.size() == before ? conditionJson : Json.write(rows);
    }

    private static boolean isGone(String text, IntPredicate gone, Set<Integer> removed) {
        if (!ActionConditions.isMonitorId(text) || !gone.test(Integer.parseInt(text))) {
            return false;
        }
        removed.add(Integer.parseInt(text));
        return true;
    }

}
