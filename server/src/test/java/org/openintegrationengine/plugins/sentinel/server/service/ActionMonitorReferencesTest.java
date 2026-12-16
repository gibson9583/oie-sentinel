/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import org.openintegrationengine.plugins.sentinel.server.alert.ServerAlertReach;
import org.openintegrationengine.plugins.sentinel.server.db.ActionRepository;
import org.openintegrationengine.plugins.sentinel.server.db.MonitorRepository;
import org.openintegrationengine.plugins.sentinel.server.log.LogMatchTestDatabase;
import org.openintegrationengine.plugins.sentinel.shared.model.Action;
import org.openintegrationengine.plugins.sentinel.shared.model.ActionType;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.MonitorType;
import org.openintegrationengine.plugins.sentinel.shared.model.OperationMode;
import org.openintegrationengine.plugins.sentinel.shared.model.ScopeType;
import org.openintegrationengine.plugins.sentinel.shared.model.Severity;

/**
 * A deleted monitor's id leaves every action's conditions, on the delete and,
 * for anything a delete left behind, at the plugin's start, so a database
 * that hands the id to a new Log monitor can't make an action receive its
 * alerts. Nothing is widened, and every change is audited.
 */
class ActionMonitorReferencesTest {

    private LogMatchTestDatabase database;
    private MockedStatic<SentinelAuditLog> audit;

    @BeforeEach
    void setUp() throws Exception {
        database = new LogMatchTestDatabase();
        audit = mockStatic(SentinelAuditLog.class);
    }

    @AfterEach
    void tearDown() throws Exception {
        audit.close();
        database.close();
    }

    @Test
    void removingAnIdNeverWidensARow() {
        assertEquals("[{\"field\":\"MONITOR\",\"operator\":\"IN\",\"value\":[\"3\"]}]",
                without("[{\"field\":\"MONITOR\",\"operator\":\"IN\",\"value\":[\"7\",\"3\"]}]"), "dropped from a list");
        assertEquals("[{\"field\":\"MONITOR\",\"operator\":\"IN\",\"value\":[]}]",
                without("[{\"field\":\"MONITOR\",\"operator\":\"IN\",\"value\":[7]}]"), "a list left empty matches nothing");
        assertEquals("[{\"field\":\" monitor \",\"operator\":\"IN\",\"value\":[]}]",
                without("[{\"field\":\" monitor \",\"operator\":\"=\",\"value\":\" 7 \"}]"), "= becomes an empty list");
        assertEquals("[{\"field\":\"SEVERITY\",\"operator\":\"=\",\"value\":\"HIGH\"}]",
                without("[{\"field\":\"MONITOR\",\"operator\":\"!=\",\"value\":\"7\"},"
                        + "{\"field\":\"SEVERITY\",\"operator\":\"=\",\"value\":\"HIGH\"}]"),
                "!= matched every monitor that exists, so it goes");
        for (String untouched : List.of("[{\"field\":\"MONITOR\",\"operator\":\"=\",\"value\":\"07\"}]",
                "[{\"field\":\"MONITOR\",\"operator\":\"IN\",\"value\":[\"3\"]}]",
                "[{\"field\":\"MONITOR_TYPE\",\"operator\":\"=\",\"value\":\"7\"}]",
                "[{\"field\":\"MONITOR\",\"operator\":\"~\",\"value\":\"7\"}]", "not json", "[]")) {
            Set<Integer> removed = new TreeSet<>();
            assertSame(untouched, ActionMonitorReferences.withoutMonitors(untouched, id -> id == 7, removed), untouched);
            assertTrue(removed.isEmpty(), untouched);
        }
    }

    @Test
    void deletingAMonitorRemovesItsIdFromEveryActionAndAuditsEachChange() {
        Monitor deleted = channelMonitor("gone");
        Monitor kept = channelMonitor("kept");
        Action both = ActionRepository.insertAction(action("both", monitorsIn(deleted.getId(), kept.getId())));
        Action other = ActionRepository.insertAction(action("other", monitorsIn(kept.getId())));

        MonitorService.delete(deleted.getId(), 42);

        assertEquals(monitorsIn(kept.getId()), ActionRepository.getAction(both.getId()).getConditionJson());
        assertEquals(monitorsIn(kept.getId()), ActionRepository.getAction(other.getId()).getConditionJson());
        audit.verify(() -> SentinelAuditLog.actionMonitorReferencesRemoved(eq(42), any(),
                eq(Set.of(deleted.getId()))));
        audit.verify(() -> SentinelAuditLog.actionMonitorReferencesRemoved(anyInt(), any(), any()),
                org.mockito.Mockito.times(1));

        // Were the id handed to a new Log monitor, the action wouldn't name it.
        Monitor reused = new Monitor();
        reused.setId(deleted.getId());
        reused.setMonitorType(MonitorType.LOG_EVENTS);
        assertFalse(ServerAlertReach.namesLog(ActionRepository.getAction(both.getId()), List.of(reused, kept)));
    }

    @Test
    void theStartRemovesIdsNoMonitorHas() {
        Monitor kept = channelMonitor("kept");
        Action dangling = ActionRepository.insertAction(action("dangling", monitorsIn(kept.getId(), 999)));
        Action clean = ActionRepository.insertAction(action("clean", monitorsIn(kept.getId())));

        assertEquals(1, ActionMonitorReferences.reconcile());

        assertEquals(monitorsIn(kept.getId()), ActionRepository.getAction(dangling.getId()).getConditionJson());
        audit.verify(() -> SentinelAuditLog.actionMonitorReferencesRemoved(eq(ActionMonitorReferences.SYSTEM_USER),
                any(), eq(Set.of(999))));
        assertEquals(0, ActionMonitorReferences.reconcile(), "nothing left the second time");
        audit.verify(() -> SentinelAuditLog.actionMonitorReferencesRemoved(anyInt(),
                org.mockito.ArgumentMatchers.argThat(action -> action.getId().equals(clean.getId())), any()), never());
    }

    /**
     * The review's case: the cleanup read every action and wrote each one
     * back whole, so an edit committed in between was lost. Each action is
     * now locked and read again before only its condition changes.
     */
    @Test
    void anEditCommittedAfterTheCleanupReadTheActionsIsKept() {
        Monitor deleted = channelMonitor("gone");
        Monitor kept = channelMonitor("kept");
        Action action = ActionRepository.insertAction(action("before", monitorsIn(deleted.getId(), kept.getId())));
        MonitorRepository.deleteMonitor(deleted.getId());
        try (MockedStatic<ActionRepository> actions = mockStatic(ActionRepository.class, CALLS_REAL_METHODS)) {
            boolean[] edited = {false};
            actions.when(() -> ActionRepository.listActions(null)).thenAnswer(call -> {
                Object listed = call.callRealMethod();
                if (!edited[0]) {
                    edited[0] = true;
                    Action edit = ActionRepository.getAction(action.getId());
                    edit.setName("renamed meanwhile");
                    ActionRepository.updateAction(edit);
                }
                return listed;
            });
            ActionMonitorReferences.removeMonitor(deleted.getId(), 42);
        }
        Action stored = ActionRepository.getAction(action.getId());
        assertEquals("renamed meanwhile", stored.getName());
        assertEquals(monitorsIn(kept.getId()), stored.getConditionJson());
    }

    /** At start, an id a monitor took after the monitors were read is not removed. */
    @Test
    void theStartKeepsAnIdAMonitorTookAfterItReadTheMonitors() {
        Monitor kept = channelMonitor("kept");
        Monitor[] late = new Monitor[1];
        Action[] naming = new Action[1];
        try (MockedStatic<MonitorRepository> monitors = mockStatic(MonitorRepository.class, CALLS_REAL_METHODS)) {
            monitors.when(() -> MonitorRepository.listMonitors(null, null, null, null)).thenAnswer(call -> {
                Object listed = call.callRealMethod();
                if (late[0] == null) {
                    late[0] = channelMonitor("late");
                    naming[0] = ActionRepository.insertAction(action("names late", monitorsIn(late[0].getId())));
                }
                return listed;
            });
            assertEquals(0, ActionMonitorReferences.reconcile());
        }
        assertEquals(monitorsIn(late[0].getId()), ActionRepository.getAction(naming[0].getId()).getConditionJson());
        assertEquals(kept.getId(), MonitorRepository.getMonitor(kept.getId()).getId());
    }

    private static String without(String condition) {
        return ActionMonitorReferences.withoutMonitors(condition, id -> id == 7, new TreeSet<>());
    }

    private static String monitorsIn(int... ids) {
        StringBuilder json = new StringBuilder("[{\"field\":\"MONITOR\",\"operator\":\"IN\",\"value\":[");
        for (int i = 0; i < ids.length; i++) {
            json.append(i > 0 ? "," : "").append('"').append(ids[i]).append('"');
        }
        return json.append("]}]").toString();
    }

    private static Monitor channelMonitor(String name) {
        Monitor monitor = new Monitor();
        monitor.setName(name);
        monitor.setMonitorType(MonitorType.INACTIVITY);
        monitor.setScopeType(ScopeType.ALL);
        monitor.setSeverity(Severity.HIGH);
        monitor.setConfigJson("{}");
        monitor.setEnabled(true);
        monitor.setMinConsecutiveBreaches(1);
        monitor.setCreatedTime(Instant.parse("2026-11-21T00:00:00Z"));
        return MonitorRepository.insertMonitor(monitor);
    }

    private static Action action(String name, String condition) {
        Action action = new Action();
        action.setName(name);
        action.setEnabled(true);
        action.setActionType(ActionType.EMAIL);
        action.setOperationMode(OperationMode.BOTH);
        action.setConditionJson(condition);
        action.setConfigJson("{\"to\":\"" + name + "@example.test\"}");
        action.setCreatedTime(Instant.now());
        return action;
    }
}
