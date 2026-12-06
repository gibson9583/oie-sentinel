/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import org.openintegrationengine.plugins.sentinel.server.log.LogMatchTestDatabase;
import org.openintegrationengine.plugins.sentinel.server.service.ActionService;
import org.openintegrationengine.plugins.sentinel.server.service.SentinelAuditLog;
import org.openintegrationengine.plugins.sentinel.shared.model.Action;
import org.openintegrationengine.plugins.sentinel.shared.model.ActionType;
import org.openintegrationengine.plugins.sentinel.shared.model.OperationMode;

/**
 * Deleting an action leaves no action escalating to its id, which some
 * databases hand to a new action, while the editor can still tell the target
 * was deleted.
 */
class ActionDeleteTest {

    private LogMatchTestDatabase database;

    @BeforeEach
    void setUp() throws Exception {
        database = new LogMatchTestDatabase();
    }

    @AfterEach
    void tearDown() throws Exception {
        database.close();
    }

    @Test
    void deletingAnActionMarksEveryEscalationToItAsDeleted() {
        Action target = ActionRepository.insertAction(action("target", null));
        Action source = ActionRepository.insertAction(action("source", target.getId()));
        Action elsewhere = ActionRepository.insertAction(action("elsewhere", source.getId()));

        List<Action> changed = ActionRepository.deleteAction(target.getId());

        assertNull(ActionRepository.getAction(target.getId()));
        Action reread = ActionRepository.getAction(source.getId());
        assertEquals(-target.getId(), reread.getEscalateToActionId(),
                "no action has a negative id, so a reused id never inherits the escalation");
        assertEquals(300, reread.getEscalateAfterSeconds(), "the editor still shows a deleted target");
        assertEquals(List.of(source.getId()), changed.stream().map(Action::getId).toList());
        assertEquals(source.getId(), ActionRepository.getAction(elsewhere.getId()).getEscalateToActionId(),
                "other escalations stay");
    }

    /** A check that refuses, under the locks, ends the delete before any write, and its refusal comes back as it is. */
    @Test
    void aRefusedCheckDeletesNothingAndItsRefusalComesBackAsItIs() {
        Action target = ActionRepository.insertAction(action("target", null));
        Action source = ActionRepository.insertAction(action("source", target.getId()));
        IllegalStateException refusal = new IllegalStateException("not this one");
        List<String> seen = new ArrayList<>();
        assertSame(refusal, assertThrows(IllegalStateException.class,
                () -> ActionRepository.deleteAction(target.getId(), stored -> {
                    seen.add(stored.getName());
                    throw refusal;
                })));
        assertEquals(List.of("target"), seen);
        assertEquals("target", ActionRepository.getAction(target.getId()).getName());
        assertEquals(target.getId(), ActionRepository.getAction(source.getId()).getEscalateToActionId());
    }

    /** The rows are locked in ascending id order, as validateDispatch locks them, so the two can't deadlock. */
    @Test
    void aDeleteLocksItsRowsInAscendingIdOrder() {
        Action low = ActionRepository.insertAction(action("low", null));
        Action target = ActionRepository.insertAction(action("target", null));
        Action high = ActionRepository.insertAction(action("high", null));
        for (Action source : List.of(low, high)) {
            source.setEscalateToActionId(target.getId());
            source.setEscalateAfterSeconds(300);
            ActionRepository.updateAction(source);
        }
        List<Integer> locked = new ArrayList<>();
        try (MockedStatic<ActionRepository> repository = mockStatic(ActionRepository.class, CALLS_REAL_METHODS)) {
            repository.when(() -> ActionRepository.lockAction(anyInt())).thenAnswer(call -> {
                locked.add(call.getArgument(0));
                return call.callRealMethod();
            });
            ActionRepository.deleteAction(target.getId());
        }
        assertEquals(List.of(low.getId(), target.getId(), high.getId()), locked);
    }

    /**
     * The review's case: an UPDATE that found the sources by scanning the
     * table locked rows in key order after this delete held its own, and
     * could deadlock with a save holding one of them. Every lock now comes
     * first, and each source is written by its key.
     */
    @Test
    void aDeleteTakesEveryLockBeforeItWritesAndWritesEachSourceByKey() {
        Action low = ActionRepository.insertAction(action("low", null));
        Action target = ActionRepository.insertAction(action("target", null));
        Action high = ActionRepository.insertAction(action("high", null));
        for (Action source : List.of(low, high)) {
            source.setEscalateToActionId(target.getId());
            source.setEscalateAfterSeconds(300);
            ActionRepository.updateAction(source);
        }
        List<String> calls = new ArrayList<>();
        try (MockedStatic<ActionRepository> repository = mockStatic(ActionRepository.class, CALLS_REAL_METHODS)) {
            repository.when(() -> ActionRepository.lockAction(anyInt())).thenAnswer(call -> {
                calls.add("lock " + call.getArgument(0));
                return call.callRealMethod();
            });
            repository.when(() -> ActionRepository.updateAction(org.mockito.ArgumentMatchers.any())).thenAnswer(call -> {
                calls.add("write " + call.<Action>getArgument(0).getId());
                return call.callRealMethod();
            });
            ActionRepository.deleteAction(target.getId());
        }
        assertEquals(List.of("lock " + low.getId(), "lock " + target.getId(), "lock " + high.getId(),
                "write " + low.getId(), "write " + high.getId()), calls);
        assertEquals(-target.getId(), ActionRepository.getAction(high.getId()).getEscalateToActionId());
    }

    /** Each action whose escalation the delete ended is audited, as the deleting user. */
    @Test
    void theServiceAuditsEveryEscalationTheDeleteEnded() {
        Action target = ActionRepository.insertAction(action("target", null));
        Action source = ActionRepository.insertAction(action("source", target.getId()));
        try (MockedStatic<SentinelAuditLog> audit = mockStatic(SentinelAuditLog.class)) {
            ActionService.delete(target.getId(), 42);
            audit.verify(() -> SentinelAuditLog.actionDeleted(eq(42), argThat(a -> a.getId().equals(target.getId()))));
            audit.verify(() -> SentinelAuditLog.actionEscalationTargetDeleted(eq(42),
                    argThat(a -> a.getId().equals(source.getId())), argThat(a -> a.getId().equals(target.getId()))));
        }
    }

    private static Action action(String name, Integer escalateTo) {
        Action action = new Action();
        action.setName(name);
        action.setEnabled(true);
        action.setActionType(ActionType.EMAIL);
        action.setOperationMode(OperationMode.BOTH);
        action.setConditionJson("[]");
        action.setConfigJson("{\"to\":\"" + name + "@example.test\"}");
        action.setCreatedTime(Instant.now());
        action.setEscalateToActionId(escalateTo);
        action.setEscalateAfterSeconds(escalateTo == null ? null : 300);
        return action;
    }
}
