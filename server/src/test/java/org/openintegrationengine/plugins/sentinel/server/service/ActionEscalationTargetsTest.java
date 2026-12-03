/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

import java.sql.Connection;
import java.sql.PreparedStatement;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import org.openintegrationengine.plugins.sentinel.server.db.ActionRepository;
import org.openintegrationengine.plugins.sentinel.server.log.LogMatchTestDatabase;
import org.openintegrationengine.plugins.sentinel.shared.model.Action;

/**
 * Sentinel 1.2.2 deleted an action with a plain DELETE, so an engine upgraded
 * from it can hold an escalation to an action that is gone, with a positive
 * id, and every save of that action was refused until the escalation was
 * cleared. The plugin's start now sets such a target to the deleted id's
 * negative, as a delete does, and the action saves again.
 */
class ActionEscalationTargetsTest {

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
    void anEscalationToAnActionGoneByAPlainDeleteIsMarkedDeletedAtStartAndTheActionSavesAgain() throws Exception {
        Action target = ActionService.create(MonitorIdentityDatabaseTestSupport.action("Target", "[]"), 1);
        Action kept = ActionService.create(MonitorIdentityDatabaseTestSupport.action("Kept", "[]"), 1);
        Action source = ActionService.create(escalating("Source", target.getId()), 1);
        Action other = ActionService.create(escalating("Other", kept.getId()), 1);
        try (Connection connection = database.connection();
                PreparedStatement delete = connection.prepareStatement("DELETE FROM sentinel_action WHERE id = ?")) {
            delete.setInt(1, target.getId());
            assertEquals(1, delete.executeUpdate(), "the 1.2.2 delete");
        }
        assertEquals("The escalation target, action " + target.getId() + ", doesn't exist",
                assertThrows(IllegalArgumentException.class, () -> describe(source.getId())).getMessage(),
                "before the start, a save is refused");

        start();
        describe(source.getId());

        Action saved = ActionRepository.getAction(source.getId());
        assertEquals("Edited", saved.getDescription());
        assertEquals(-target.getId(), saved.getEscalateToActionId(), "a deleted target, as a delete leaves it");
        assertEquals(300, saved.getEscalateAfterSeconds(), "the editor still shows a deleted target");
        assertEquals(kept.getId(), ActionRepository.getAction(other.getId()).getEscalateToActionId());
        audit.verify(() -> SentinelAuditLog.actionEscalationTargetDeleted(eq(ActionMonitorReferences.SYSTEM_USER),
                argThat(a -> a.getId().equals(source.getId())), argThat(a -> a.getId().equals(target.getId()))));
        audit.verify(() -> SentinelAuditLog.actionEscalationTargetDeleted(anyInt(), argThat(a -> true),
                argThat(a -> true)), times(1));
        assertEquals(0, ActionEscalationTargets.reconcile(), "nothing left the second time");
    }

    /** A target set again between the list read and the action's lock is the one judged, and kept. */
    @Test
    void aTargetSetAgainBeforeTheLockIsKept() throws Exception {
        Action target = ActionService.create(MonitorIdentityDatabaseTestSupport.action("Target", "[]"), 1);
        Action kept = ActionService.create(MonitorIdentityDatabaseTestSupport.action("Kept", "[]"), 1);
        Action source = ActionService.create(escalating("Source", target.getId()), 1);
        sql("DELETE FROM sentinel_action WHERE id = " + target.getId());
        try (MockedStatic<ActionRepository> rows = mockStatic(ActionRepository.class, CALLS_REAL_METHODS)) {
            rows.when(() -> ActionRepository.lockAction(source.getId())).thenAnswer(call -> {
                sql("UPDATE sentinel_action SET escalate_to_action_id = " + kept.getId() + " WHERE id = " + source.getId());
                return call.callRealMethod();
            });
            assertEquals(0, ActionEscalationTargets.reconcile());
        }
        assertEquals(kept.getId(), ActionRepository.getAction(source.getId()).getEscalateToActionId());
        audit.verify(() -> SentinelAuditLog.actionEscalationTargetDeleted(anyInt(), argThat(a -> true),
                argThat(a -> true)), never());
    }

    /** Another connection's statement, committed at once. */
    private void sql(String statement) throws Exception {
        try (Connection connection = database.connection();
                PreparedStatement update = connection.prepareStatement(statement)) {
            assertEquals(1, update.executeUpdate(), statement);
        }
    }

    /** What the plugin's start runs on the actions before anything dispatches. */
    private static void start() {
        ActionMonitorReferences.reconcile();
        ActionEscalationTargets.reconcile();
    }

    /** An edit that changes only the description, as the editor sends it. */
    private static void describe(int id) {
        Action edit = ActionService.get(id);
        edit.setDescription("Edited");
        ActionService.update(id, edit, 1);
    }

    private static Action escalating(String name, int target) {
        Action action = MonitorIdentityDatabaseTestSupport.action(name, "[]");
        action.setEscalateToActionId(target);
        action.setEscalateAfterSeconds(300);
        return action;
    }
}
