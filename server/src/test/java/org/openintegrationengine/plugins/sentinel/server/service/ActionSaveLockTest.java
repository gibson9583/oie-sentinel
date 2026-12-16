/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import org.openintegrationengine.plugins.sentinel.server.db.ActionRepository;
import org.openintegrationengine.plugins.sentinel.server.db.MonitorRepository;
import org.openintegrationengine.plugins.sentinel.server.log.LogMatchTestDatabase;
import org.openintegrationengine.plugins.sentinel.shared.model.Action;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;

/**
 * An action save can't write a monitor id or an escalation target that is
 * gone: every caller is refused one that doesn't exist, and a checked save
 * holds the rows it relies on, from its check through its write, so a delete
 * meanwhile waits and then cleans up after it.
 */
class ActionSaveLockTest {

    private LogMatchTestDatabase database;
    private MockedStatic<SentinelAuditLog> audit;
    private Monitor first;
    private Monitor second;

    @BeforeEach
    void setUp() throws Exception {
        database = new LogMatchTestDatabase();
        audit = mockStatic(SentinelAuditLog.class);
        first = MonitorIdentityDatabaseTestSupport.legacyMonitor("First", "{}", null);
        second = MonitorIdentityDatabaseTestSupport.legacyMonitor("Second", "{}", null);
    }

    @AfterEach
    void tearDown() throws Exception {
        audit.close();
        database.close();
    }

    /** The review's case: an editor opened before a monitor's delete wrote its id back. */
    @Test
    void anyCallersSaveIsRefusedAMonitorIdNoMonitorHas() {
        int gone = second.getId() + 100;
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> ActionService.create(
                MonitorIdentityDatabaseTestSupport.action("Stale", MonitorIdentityDatabaseTestSupport.condition("IN",
                        String.valueOf(first.getId()), String.valueOf(gone))), 1));
        assertEquals("A Monitor condition names monitor " + gone + ", which doesn't exist", refused.getMessage());
        for (String operator : List.of("=", "!=", ">=")) {
            assertThrows(IllegalArgumentException.class, () -> ActionService.create(MonitorIdentityDatabaseTestSupport
                    .action("Stale " + operator, MonitorIdentityDatabaseTestSupport.condition(operator,
                            String.valueOf(gone))), 1), operator);
        }
        // "05" names no monitor at all, so it isn't an id that is gone.
        ActionService.create(MonitorIdentityDatabaseTestSupport.action("Odd",
                MonitorIdentityDatabaseTestSupport.condition("=", "05")), 1);
    }

    @Test
    void aPositiveEscalationTargetMustExistAndADeletedTargetsNegativeIdStays() {
        Action escalating = MonitorIdentityDatabaseTestSupport.action("Escalating", "[]");
        escalating.setEscalateToActionId(999);
        escalating.setEscalateAfterSeconds(300);
        assertEquals("The escalation target, action 999, doesn't exist",
                assertThrows(IllegalArgumentException.class, () -> ActionService.create(escalating, 1)).getMessage());
        escalating.setEscalateToActionId(-999);
        ActionService.create(escalating, 1);
    }

    /**
     * The review's case: a restricted user's save checked the monitors, and
     * an administrator's delete could come between the check and the write.
     * The check now runs after the save locked the named monitors and its
     * actions, monitors first and each in ascending id order, as an import
     * locks them.
     */
    @Test
    void aCheckedSaveLocksWhatItReliesOnBeforeItsCheck() {
        Action target = ActionService.create(MonitorIdentityDatabaseTestSupport.action("Target", "[]"), 1);
        Action saved = ActionService.create(MonitorIdentityDatabaseTestSupport.action("Saved", "[]"), 1);
        Action incoming = MonitorIdentityDatabaseTestSupport.action("Saved", "[{\"field\":\"MONITOR\","
                + "\"operator\":\"!=\",\"value\":\"" + second.getId() + "\"},{\"field\":\"MONITOR\",\"operator\":\"IN\","
                + "\"value\":[\"" + first.getId() + "\"]}]");
        incoming.setEscalateToActionId(target.getId());
        incoming.setEscalateAfterSeconds(300);
        List<String> calls = new ArrayList<>();
        try (MockedStatic<MonitorRepository> monitors = mockStatic(MonitorRepository.class, CALLS_REAL_METHODS);
                MockedStatic<ActionRepository> actions = mockStatic(ActionRepository.class, CALLS_REAL_METHODS)) {
            monitors.when(() -> MonitorRepository.lockMonitor(anyInt())).thenAnswer(call -> {
                calls.add("monitor " + call.getArgument(0));
                return call.callRealMethod();
            });
            actions.when(() -> ActionRepository.lockAction(anyInt())).thenAnswer(call -> {
                calls.add("action " + call.getArgument(0));
                return call.callRealMethod();
            });
            ActionService.updateChecked(saved.getId(), incoming, 1, false, (existing, next) -> {
                calls.add("check " + existing.getName());
            });
        }
        assertEquals(List.of("monitor " + first.getId(), "monitor " + second.getId(),
                "action " + Math.min(target.getId(), saved.getId()), "action " + Math.max(target.getId(), saved.getId()),
                "check Saved"), calls);
    }
}
