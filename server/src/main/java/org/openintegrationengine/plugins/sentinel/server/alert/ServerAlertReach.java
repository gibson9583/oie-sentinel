/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.alert;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.openintegrationengine.plugins.sentinel.server.db.MonitorRepository;
import org.openintegrationengine.plugins.sentinel.shared.model.Action;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.MonitorType;
import org.openintegrationengine.plugins.sentinel.shared.model.SubjectType;

/**
 * Which actions could receive a Log alert, for the rule that a user with
 * channel restrictions may not create, change, delete or import one. It is
 * the dispatcher's own rule ({@link ActionConditionMatcher#namesLog}), asked
 * for every Log monitor the action could name: each existing one, and a
 * future one for every monitor id the action's conditions name that no
 * monitor has yet. Escalation targets skip their other conditions, so naming
 * Log is all it takes; an action with a channel, channel group or channel tag
 * row never qualifies, whatever that row's operator.
 *
 * <p>A monitor id in a condition names a monitor that exists: deleting a
 * monitor removes its id from every action ({@code ActionMonitorReferences}),
 * so an id no monitor has can only become a new monitor's.</p>
 */
public final class ServerAlertReach {

    /** Every server monitor type's name. */
    private static final List<String> SERVER_TYPES = serverTypes();

    private final Set<Integer> logMonitorIds = new HashSet<>();
    private final Set<Integer> monitorIds = new HashSet<>();

    private ServerAlertReach(Collection<Monitor> monitors) {
        for (Monitor monitor : monitors) {
            if (monitor == null || monitor.getId() == null) {
                continue;
            }
            monitorIds.add(monitor.getId());
            if (monitor.getMonitorType() != null && monitor.getMonitorType().subjectType() == SubjectType.SERVER) {
                logMonitorIds.add(monitor.getId());
            }
        }
    }

    /** One read of the monitors, for checking several actions against them. */
    public static ServerAlertReach current() {
        return new ServerAlertReach(MonitorRepository.listMonitors(null, null, null, null));
    }

    /** The check against these monitors. */
    public static ServerAlertReach of(Collection<Monitor> monitors) {
        return new ServerAlertReach(monitors);
    }

    /** @return {@link #namesLog(Action)} against these monitors */
    public static boolean namesLog(Action action, Collection<Monitor> monitors) {
        return new ServerAlertReach(monitors).namesLog(action);
    }

    /**
     * Whether the action could name Log against some set of monitors: it has
     * no channel row and some {@code MONITOR_TYPE} or {@code MONITOR} row with
     * {@code =} or {@code IN}. When this is false, {@link #namesLog} is too,
     * without reading the monitors.
     */
    public static boolean mayNameLog(Action action) {
        ActionConditions conditions = ActionConditions.of(action);
        if (conditions.shape() != ActionConditions.Shape.ROWS || conditions.hasChannelRow()) {
            return false;
        }
        for (ActionConditions.Row row : conditions.rows()) {
            if ((row.field() == ActionConditions.Field.MONITOR_TYPE || row.field() == ActionConditions.Field.MONITOR)
                    && !row.named().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** @return whether the action could receive a Log alert; see the class comment */
    public boolean namesLog(Action action) {
        if (action == null) {
            return false;
        }
        ActionConditions conditions = ActionConditions.of(action);
        List<Integer> candidates = new ArrayList<>(new TreeSet<>(logMonitorIds));
        for (ActionConditions.Row row : conditions.rows()) {
            if (row.field() == ActionConditions.Field.MONITOR) {
                for (String named : row.named()) {
                    if (ActionConditions.isMonitorId(named) && !monitorIds.contains(Integer.valueOf(named))) {
                        candidates.add(Integer.valueOf(named)); // a Log monitor could get this id later
                    }
                }
            }
        }
        candidates.add(null); // a Log monitor this action names only by type
        for (String type : SERVER_TYPES) {
            for (Integer id : candidates) {
                if (ActionConditionMatcher.namesLog(conditions, type, id)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<String> serverTypes() {
        List<String> types = new ArrayList<>();
        for (MonitorType type : MonitorType.values()) {
            if (type.subjectType() == SubjectType.SERVER) {
                types.add(type.name());
            }
        }
        return List.copyOf(types);
    }
}
