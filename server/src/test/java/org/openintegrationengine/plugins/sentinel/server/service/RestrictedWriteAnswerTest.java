/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import com.mirth.connect.client.core.api.MirthApiException;
import com.mirth.connect.model.ServerEvent;
import com.mirth.connect.server.controllers.EventController;
import com.mirth.connect.server.util.SqlConfig;

import org.openintegrationengine.plugins.sentinel.server.db.ActionRepository;
import org.openintegrationengine.plugins.sentinel.server.log.LogMatchTestDatabase;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.shared.model.Action;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.MonitorType;

/**
 * The answers a caller with channel restrictions gets when a write names a Log
 * monitor, through the servlet and the real services and Derby schema: the
 * answer for an id nothing has, given at the same point of the checks, so no
 * answer tells a Log monitor's id from an unused one.
 */
class RestrictedWriteAnswerTest {

    /** An id no monitor or action has. */
    private static final int UNUSED = 987654;

    /** A condition no Log alert matches. */
    private static final String CHANNEL_ROW = "[{\"field\":\"CHANNEL\",\"operator\":\"=\",\"value\":\"c-1\"}]";

    private LogMatchTestDatabase database;
    private MockedStatic<EventController> events;
    private Monitor log;
    private Monitor channel;

    @BeforeEach
    void setUp() throws Exception {
        database = new LogMatchTestDatabase();
        EventController eventController = mock(EventController.class);
        events = mockStatic(EventController.class);
        events.when(EventController::getInstance).thenReturn(eventController);
        org.mockito.Mockito.doNothing().when(eventController).dispatchEvent(any(ServerEvent.class));
        Monitor logMonitor = MonitorIdentityDatabaseTestSupport.monitor("Log errors", "{}", null);
        logMonitor.setMonitorType(MonitorType.LOG_EVENTS);
        log = MonitorService.create(logMonitor, 1);
        channel = MonitorService.create(MonitorIdentityDatabaseTestSupport.monitor("Inactivity", "{}", null), 1);
        MonitorService.create(MonitorIdentityDatabaseTestSupport.monitor("Other", "{}", null), 1);
    }

    @AfterEach
    void tearDown() throws Exception {
        events.close();
        database.close();
    }

    /**
     * The review's case: the servlet refused a Log suppressing monitor before
     * the service's checks, and a missing one only after the name, type, scope
     * and config checks, so a body with something else wrong told them apart.
     */
    @ParameterizedTest
    @ValueSource(strings = {"valid", "blank name", "no severity", "taken name"})
    void aLogSuppressingMonitorGetsTheMissingOnesAnswerWhateverElseTheBodyGetsWrong(String body) {
        for (boolean update : new boolean[] {false, true}) {
            Answer missing = saveMonitor(true, update, body, UNUSED);
            Answer hidden = saveMonitor(true, update, body, log.getId());
            assertEquals(missing.renamed(UNUSED, log.getId()), hidden, body + (update ? ", update" : ", create"));
            assertEquals(switch (body) {
                case "blank name" -> new Answer(400, "Monitor name is required");
                case "no severity" -> new Answer(400, "Severity is required");
                default -> new Answer(400, "Suppressing monitor " + UNUSED + " does not exist");
            }, missing);
        }

        // Control: without restrictions the Log monitor is there, refused for its kind.
        Answer unrestricted = saveMonitor(false, false, "valid", log.getId());
        assertEquals(400, unrestricted.status());
        assertNotEquals("Suppressing monitor " + log.getId() + " does not exist", unrestricted.text());
    }

    /**
     * The review's case: a MONITOR row beside a channel row, or with
     * {@code !=}, passes the Log check, and then a missing id was refused
     * while a Log monitor's id saved. Both get the missing id's answer, on a
     * create and on an update, with the body otherwise valid or not.
     */
    @ParameterizedTest
    @ValueSource(strings = {"channel and =", "channel and !=", "!=", "!= and blank name"})
    void aLogMonitorsIdInAnActionGetsTheMissingIdsAnswer(String body) {
        Action stored = ActionService.create(MonitorIdentityDatabaseTestSupport.action("Stored", CHANNEL_ROW), 1);
        for (Integer id : new Integer[] {null, stored.getId()}) {
            Answer missing = saveAction(true, id, body, UNUSED);
            Answer hidden = saveAction(true, id, body, log.getId());
            assertEquals(missing.renamed(UNUSED, log.getId()), hidden, body + (id == null ? ", create" : ", update"));
            assertEquals(body.endsWith("blank name") ? new Answer(400, "Action name is required")
                    : new Answer(400, "A Monitor condition names monitor " + UNUSED + ", which doesn't exist"), missing);
        }
        assertEquals(CHANNEL_ROW, ActionRepository.getAction(stored.getId()).getConditionJson());

        // Controls: a channel monitor's id saves for them, and a Log monitor's for a caller without restrictions.
        if (!body.endsWith("blank name")) {
            caller(true).updateAction(stored.getId(), Json.write(action(body, channel.getId())));
            caller(false).updateAction(stored.getId(), Json.write(action(body, log.getId())));
            assertEquals(action(body, log.getId()).getConditionJson(),
                    ActionRepository.getAction(stored.getId()).getConditionJson());
        }
    }

    /** A Log monitor's id the stored action already names is in the action list, so they may keep it. */
    @Test
    void aRestrictedCallerStillEditsAnActionThatAlreadyNamesALogMonitor() {
        Action stored = ActionService.create(MonitorIdentityDatabaseTestSupport.action("Not that one",
                monitorRow("!=", log.getId())), 1);
        Action edit = Json.read(caller(true).getAction(stored.getId()), Action.class);
        edit.setDescription("Edited");
        caller(true).updateAction(stored.getId(), Json.write(edit));
        assertEquals("Edited", ActionRepository.getAction(stored.getId()).getDescription());

        edit.setConditionJson(CHANNEL_ROW.replace("}]", "}," + monitorRow("=", log.getId()).substring(1)));
        caller(true).updateAction(stored.getId(), Json.write(edit));
        assertEquals(edit.getConditionJson(), ActionRepository.getAction(stored.getId()).getConditionJson());
    }

    /**
     * The review's case: a delete's Log check read the action before the
     * delete's locks, so a save in between could make it name Log, and a
     * caller with channel restrictions then deleted it. Here an
     * administrator's save makes it name the Log monitor right after the
     * action's first read; the check reads it again under the locks.
     */
    @Test
    void aDeleteChecksTheActionAsItIsUnderTheDeletesLocks() {
        Action stored = ActionService.create(MonitorIdentityDatabaseTestSupport.action("Page", CHANNEL_ROW), 1);
        Action logPage = MonitorIdentityDatabaseTestSupport.action("Page", monitorRow("=", log.getId()));
        boolean[] changed = {false};
        Probe probe = probe(true);
        Answer refused;
        try (MockedStatic<ActionRepository> rows = mockStatic(ActionRepository.class, CALLS_REAL_METHODS)) {
            rows.when(() -> ActionRepository.getAction(stored.getId())).thenAnswer(call -> {
                Object read = call.callRealMethod();
                if (!changed[0]) {
                    changed[0] = true;
                    ActionService.update(stored.getId(), logPage, 1);
                }
                return read;
            });
            refused = answer(() -> probe.removeAction(stored.getId()));
        }
        assertTrue(changed[0]);
        assertEquals(403, refused.status());
        assertTrue(refused.text().startsWith("Only users without channel restrictions can create, change, delete"),
                refused.text());
        assertEquals(logPage.getConditionJson(), ActionRepository.getAction(stored.getId()).getConditionJson());
        assertFalse(probe.asked.contains(true), "asked inside a transaction: " + probe.asked);

        // Control: an action that doesn't name Log is theirs to delete.
        Action other = ActionService.create(MonitorIdentityDatabaseTestSupport.action("Other page", CHANNEL_ROW), 1);
        probe.removeAction(other.getId());
        assertNull(ActionRepository.getAction(other.getId()));
        assertFalse(probe.asked.contains(true), "asked inside a transaction: " + probe.asked);
    }

    /**
     * The review's case: an action save's Log check asked for the caller's
     * channel restrictions inside the save's transaction. With rbac installed,
     * a cache miss reads rbac's tables through the engine's session manager,
     * so the read joined that transaction. Both kinds of caller ask before it.
     */
    @Test
    void anActionSaveAsksForTheCallersRestrictionsBeforeItsTransaction() {
        for (boolean restricted : new boolean[] {true, false}) {
            Probe probe = probe(restricted);
            Action created = Json.read(probe.createAction(Json.write(MonitorIdentityDatabaseTestSupport.action(
                    "Page " + restricted, CHANNEL_ROW))), Action.class);
            created.setDescription("Edited");
            probe.updateAction(created.getId(), Json.write(created));
            assertFalse(probe.asked.isEmpty());
            assertFalse(probe.asked.contains(true), "asked inside a transaction: " + probe.asked);
        }
    }

    private Answer saveAction(boolean restricted, Integer id, String body, int monitorId) {
        String json = Json.write(action(body, monitorId));
        RestrictedImportTest.Caller caller = caller(restricted);
        return answer(id == null ? () -> caller.createAction(json) : () -> caller.updateAction(id, json));
    }

    /** An action whose MONITOR row names the id, as the body says. */
    private static Action action(String body, int monitorId) {
        String operator = body.contains("!=") ? "!=" : "=";
        String condition = body.startsWith("channel")
                ? CHANNEL_ROW.replace("}]", "}," + monitorRow(operator, monitorId).substring(1))
                : monitorRow(operator, monitorId);
        return MonitorIdentityDatabaseTestSupport.action(body.endsWith("blank name") ? " " : "Page", condition);
    }

    private static String monitorRow(String operator, int monitorId) {
        return "[{\"field\":\"MONITOR\",\"operator\":\"" + operator + "\",\"value\":\"" + monitorId + "\"}]";
    }

    private Answer saveMonitor(boolean restricted, boolean update, String body, int parentId) {
        Monitor monitor = MonitorIdentityDatabaseTestSupport.monitor(
                switch (body) {
                    case "blank name" -> " ";
                    case "taken name" -> "Other";
                    default -> "Under it";
                }, "{}", parentId);
        if (body.equals("no severity")) {
            monitor.setSeverity(null);
        }
        String json = Json.write(monitor);
        RestrictedImportTest.Caller caller = caller(restricted);
        return answer(update ? () -> caller.updateMonitor(channel.getId(), json) : () -> caller.createMonitor(json));
    }

    static Probe probe(boolean restricted) {
        Probe probe = mock(Probe.class, CALLS_REAL_METHODS);
        probe.restricted = restricted;
        probe.asked = new ArrayList<>();
        return probe;
    }

    static RestrictedImportTest.Caller caller(boolean restricted) {
        RestrictedImportTest.Caller caller = mock(RestrictedImportTest.Caller.class, CALLS_REAL_METHODS);
        caller.restricted = restricted;
        return caller;
    }

    static Answer answer(Executable request) {
        MirthApiException failure = assertThrows(MirthApiException.class, request);
        return new Answer(failure.getResponse().getStatus(), String.valueOf(failure.getResponse().getEntity()));
    }

    /** A caller that notes, each time it is asked for its restrictions, whether a transaction is open. */
    public static class Probe extends RestrictedImportTest.Caller {
        List<Boolean> asked;

        @Override
        protected boolean doesUserHaveChannelRestrictions() {
            asked.add(SqlConfig.getInstance().getSqlSessionManager().isManagedSessionStarted());
            return super.doesUserHaveChannelRestrictions();
        }
    }

    /** A refusal's status and text. */
    record Answer(int status, String text) {
        /** This answer as it reads for another id. */
        Answer renamed(int from, int to) {
            return new Answer(status, text.replace(String.valueOf(from), String.valueOf(to)));
        }
    }
}
