/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.servlet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import com.fasterxml.jackson.databind.JsonNode;
import com.mirth.connect.client.core.api.MirthApiException;

import org.openintegrationengine.plugins.sentinel.server.db.ActionRepository;
import org.openintegrationengine.plugins.sentinel.server.db.MonitorRepository;
import org.openintegrationengine.plugins.sentinel.server.service.ActionService;
import org.openintegrationengine.plugins.sentinel.server.service.ExportImportService;
import org.openintegrationengine.plugins.sentinel.server.service.MaintenanceWindowService;
import org.openintegrationengine.plugins.sentinel.server.service.MonitorService;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.shared.model.Action;
import org.openintegrationengine.plugins.sentinel.shared.model.ActionType;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.MonitorType;
import org.openintegrationengine.plugins.sentinel.shared.model.OperationMode;
import org.openintegrationengine.plugins.sentinel.shared.model.ScopeType;

/**
 * The Log access rule applied to actions and export. A channel-restricted
 * manager can't create, change, delete or import an action that can receive
 * Log alerts, and doesn't get Log monitors in an export. Channel-scoped
 * actions stay open to that manager, and an unrestricted caller is never
 * refused.
 */
class ServerAlertActionAuthorizationTest {

    private static final String FORBIDDEN = "Only users without channel restrictions can create, change, delete "
            + "or import an action whose conditions name Log lines, a Log monitor, or a monitor this server "
            + "doesn't have";
    private static final int LOG_MONITOR = 5;
    private static final int CHANNEL_MONITOR = 6;
    /** Stored: 1 has no conditions, 2 and 3 are channel-scoped, 1 escalates to 3, and 4 names the Log monitor. */
    private static final int UNFILTERED = 1;
    private static final int CHANNEL_SCOPED = 2;
    private static final int ESCALATION_TARGET = 3;
    private static final int LOG_ACTION = 4;
    private static final String CHANNEL = "[{\"field\":\"CHANNEL\",\"operator\":\"=\",\"value\":\"c-1\"}]";

    private final List<Action> stored = new ArrayList<>();
    private final List<Monitor> monitors = new ArrayList<>();
    /** What the stand-in service wrote after the check passed. */
    private final List<Action> written = new ArrayList<>();
    private final List<Integer> deleted = new ArrayList<>();
    private MockedStatic<ActionRepository> actionRows;
    private MockedStatic<MonitorRepository> monitorRows;
    private MockedStatic<ActionService> actions;
    private MockedStatic<MonitorService> monitorService;
    private MockedStatic<MaintenanceWindowService> windows;
    private MockedStatic<ExportImportService> imports;

    @BeforeEach
    void setUp() {
        stored.add(action(UNFILTERED, "Page everyone", null, ESCALATION_TARGET));
        stored.add(action(CHANNEL_SCOPED, "Channel team", CHANNEL, null));
        stored.add(action(ESCALATION_TARGET, "Escalation desk", CHANNEL, null));
        stored.add(action(LOG_ACTION, "Log page", "[{\"field\":\"MONITOR\",\"operator\":\"IN\",\"value\":[\"5\"]}]", null));
        monitors.add(monitor(LOG_MONITOR, "Log errors", MonitorType.LOG_EVENTS));
        monitors.add(monitor(CHANNEL_MONITOR, "Inactivity", MonitorType.INACTIVITY));

        actionRows = mockStatic(ActionRepository.class);
        actionRows.when(() -> ActionRepository.listActions(null)).thenReturn(stored);
        monitorRows = mockStatic(MonitorRepository.class);
        monitorRows.when(() -> MonitorRepository.listMonitors(null, null, null, null)).thenReturn(monitors);
        actions = mockStatic(ActionService.class);
        actions.when(ActionService::list).thenReturn(stored);
        actions.when(() -> ActionService.get(anyInt())).thenAnswer(call -> stored.stream()
                .filter(action -> action.getId().equals(call.getArgument(0))).findFirst().orElseThrow());
        // The service runs the servlet's check under its locks, and writes only if it passes.
        actions.when(() -> ActionService.createChecked(any(), anyInt(), anyBoolean(), any())).thenAnswer(call -> {
            call.<ActionService.SaveCheck>getArgument(3).check(null, call.getArgument(0));
            written.add(call.getArgument(0));
            return call.getArgument(0);
        });
        actions.when(() -> ActionService.updateChecked(anyInt(), any(), anyInt(), anyBoolean(), any())).thenAnswer(call -> {
            call.<ActionService.SaveCheck>getArgument(4).check(ActionService.get(call.getArgument(0)),
                    call.getArgument(1));
            written.add(call.getArgument(1));
            return call.getArgument(1);
        });
        actions.when(() -> ActionService.deleteChecked(anyInt(), anyInt(), any())).thenAnswer(call -> {
            call.<ActionService.DeleteCheck>getArgument(2).check(ActionService.get(call.getArgument(0)));
            deleted.add(call.getArgument(0));
            return null;
        });
        monitorService = mockStatic(MonitorService.class);
        monitorService.when(MonitorService::list).thenReturn(monitors);
        windows = mockStatic(MaintenanceWindowService.class);
        windows.when(MaintenanceWindowService::list).thenReturn(List.of());
        // Only the writer is replaced; reading entries and building the export are real.
        imports = mockStatic(ExportImportService.class,
                call -> "importDocument".equals(call.getMethod().getName()) ? null : call.callRealMethod());
    }

    @AfterEach
    void tearDown() {
        imports.close();
        windows.close();
        monitorService.close();
        actions.close();
        monitorRows.close();
        actionRows.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            ",\"conditionJson\":\"[{\\\"field\\\":\\\"MONITOR_TYPE\\\",\\\"operator\\\":\\\"=\\\",\\\"value\\\":\\\"LOG_EVENTS\\\"}]\"",
            ",\"conditionJson\":\"[{\\\"field\\\":\\\"MONITOR\\\",\\\"operator\\\":\\\"IN\\\",\\\"value\\\":[\\\"5\\\"]}]\"",
            ",\"conditionJson\":\"[{\\\"field\\\":\\\"MONITOR\\\",\\\"operator\\\":\\\"=\\\",\\\"value\\\":\\\"99\\\"}]\"",
            // The dispatcher trims a padded field name, so the save check does too.
            ",\"conditionJson\":\"[{\\\"field\\\":\\\" MONITOR_TYPE \\\",\\\"operator\\\":\\\"=\\\",\\\"value\\\":\\\"LOG_EVENTS\\\"}]\""})
    void aRestrictedManagerCannotCreateAnActionThatNamesLog(String condition) {
        assertForbidden(() -> servlet(true).createAction(body("New page", condition)));
        assertEquals(List.of(), written, "nothing written");

        servlet(false).createAction(body("New page", condition));
        assertEquals(1, written.size(), "written for an unrestricted caller");
    }

    /** As in 1.2.2: catch-all, severity-only, channel monitor type and channel actions, now never Log alerts. */
    @ParameterizedTest
    @ValueSource(strings = {
            "",
            ",\"conditionJson\":\"[{\\\"field\\\":\\\"SEVERITY\\\",\\\"operator\\\":\\\">=\\\",\\\"value\\\":\\\"HIGH\\\"}]\"",
            ",\"conditionJson\":\"[{\\\"field\\\":\\\"MONITOR_TYPE\\\",\\\"operator\\\":\\\"=\\\",\\\"value\\\":\\\"INACTIVITY\\\"}]\"",
            ",\"conditionJson\":\"[{\\\"field\\\":\\\"MONITOR_TYPE\\\",\\\"operator\\\":\\\"!=\\\",\\\"value\\\":\\\"LOG_EVENTS\\\"}]\"",
            ",\"conditionJson\":\"[{\\\"field\\\":\\\"CHANNEL\\\",\\\"operator\\\":\\\"=\\\",\\\"value\\\":\\\"c-1\\\"}]\"",
            // A channel row means it can never receive a Log alert, so naming Log beside it is harmless.
            ",\"conditionJson\":\"[{\\\"field\\\":\\\"CHANNEL\\\",\\\"operator\\\":\\\"=\\\",\\\"value\\\":\\\"c-1\\\"},"
                    + "{\\\"field\\\":\\\"MONITOR_TYPE\\\",\\\"operator\\\":\\\"=\\\",\\\"value\\\":\\\"LOG_EVENTS\\\"}]\"",
            // Names no monitor: a monitor id is never written with a leading zero.
            ",\"conditionJson\":\"[{\\\"field\\\":\\\"MONITOR\\\",\\\"operator\\\":\\\"=\\\",\\\"value\\\":\\\"05\\\"}]\""})
    void aRestrictedManagerCanStillCreateEveryOtherAction(String condition) {
        servlet(true).createAction(body("Page everyone", condition));
        actions.verify(() -> ActionService.createChecked(any(), eq(42), eq(true), any()));
    }

    /** The id in a create body is never used: it can't stand in for a stored action in any check. */
    @Test
    void aCreateIgnoresTheIdInItsBody() {
        servlet(true).createAction("{\"id\":" + LOG_ACTION + ",\"name\":\"New\",\"actionType\":\"EMAIL\","
                + "\"operationMode\":\"ON_PROBLEM\",\"enabled\":true}");
        actions.verify(() -> ActionService.createChecked(org.mockito.ArgumentMatchers.argThat(a -> a.getId() == null),
                eq(42), eq(true), any()));
    }

    @Test
    void aRestrictedManagerCannotChangeAnActionThatNamesLogFromEitherSide() {
        assertForbidden(() -> servlet(true).updateAction(LOG_ACTION, body("Log page", "")));
        assertForbidden(() -> servlet(true).updateAction(UNFILTERED, body("Page everyone", logCondition())));
        assertEquals(List.of(), written, "nothing written");

        servlet(true).updateAction(UNFILTERED, body("Page everyone", ""));
        servlet(true).updateAction(CHANNEL_SCOPED, body("Channel team", ""));
        servlet(false).updateAction(LOG_ACTION, body("Log page", ""));
        assertEquals(3, written.size());
    }

    @Test
    void aRestrictedManagerCannotDeleteAnActionThatNamesLog() {
        assertForbidden(() -> servlet(true).removeAction(LOG_ACTION));
        assertEquals(List.of(), deleted, "nothing deleted");

        servlet(true).removeAction(UNFILTERED);
        servlet(true).removeAction(ESCALATION_TARGET);
        servlet(false).removeAction(LOG_ACTION);
        assertEquals(List.of(UNFILTERED, ESCALATION_TARGET, LOG_ACTION), deleted);
        actions.verify(() -> ActionService.deleteChecked(anyInt(), eq(42), any()), times(4)); // the refused one too
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"name\":\"Imported page\",\"conditionJson\":\"[{\\\"field\\\":\\\"MONITOR\\\",\\\"operator\\\":\\\"IN\\\","
                    + "\\\"value\\\":[\\\"Log errors\\\"]}]\"}",
            "{\"name\":\" log PAGE \"}",
            "{\"name\":\"Unreadable\",\"operationMode\":\"SOMETIMES\"}",
            "{\"name\":\"Imported page\",\"conditionJson\":\"[{\\\"field\\\":\\\"MONITOR\\\",\\\"operator\\\":\\\"IN\\\","
                    + "\\\"value\\\":[\\\"No such monitor\\\"]}]\"}"})
    void aRestrictedManagersImportIsNeverRefusedWholeAndTheImportIsToldTheyAreRestricted(String entry) {
        String document = "{\"schemaVersion\":3,\"actions\":[" + entry + "]}";
        servlet(true).importConfiguration(document);
        imports.verify(() -> ExportImportService.importDocument(any(), eq(42), eq(true)));
        // The import skips such an entry by itself (RestrictedImportTest); the servlet reads none of them.
        monitorRows.verify(() -> MonitorRepository.listMonitors(null, null, null, null), never());
        actions.verify(ActionService::list, never());

        servlet(false).importConfiguration(document);
        imports.verify(() -> ExportImportService.importDocument(any(), eq(42), eq(false)));
    }

    @Test
    void anExportForARestrictedManagerLeavesLogMonitorsOut() throws Exception {

        JsonNode restricted = Json.mapper().readTree(servlet(true).exportConfiguration());
        assertEquals(List.of("Inactivity"), names(restricted.path("monitors")));
        assertFalse(restricted.toString().contains("Log errors"), "not even as an action's monitor name");
        assertEquals("5", named(restricted.path("actions"), "Log page").path("unresolvedMonitorIds").get(0).asText());

        JsonNode unrestricted = Json.mapper().readTree(servlet(false).exportConfiguration());
        assertEquals(List.of("Inactivity", "Log errors"), names(unrestricted.path("monitors")));
        assertTrue(named(unrestricted.path("actions"), "Log page").path("conditionJson").asText().contains("Log errors"));
    }

    /** Entry names, sorted. */
    private static List<String> names(JsonNode entries) {
        List<String> names = new ArrayList<>();
        entries.forEach(entry -> names.add(entry.path("name").asText()));
        names.sort(null);
        return names;
    }

    private static JsonNode named(JsonNode entries, String name) {
        for (JsonNode entry : entries) {
            if (name.equals(entry.path("name").asText())) {
                return entry;
            }
        }
        throw new AssertionError("no entry named " + name + " in " + entries);
    }

    private static String logCondition() {
        return ",\"conditionJson\":" + Json.write("[{\"field\":\"MONITOR_TYPE\",\"operator\":\"=\",\"value\":\"LOG_EVENTS\"}]");
    }

    private static String body(String name, String condition) {
        return "{\"name\":\"" + name + "\",\"actionType\":\"EMAIL\",\"operationMode\":\"ON_PROBLEM\",\"enabled\":true"
                + condition + "}";
    }

    private static void assertForbidden(Executable request) {
        MirthApiException failure = assertThrows(MirthApiException.class, request);
        assertEquals(403, failure.getResponse().getStatus());
        assertEquals(FORBIDDEN, failure.getResponse().getEntity());
    }

    private static Action action(int id, String name, String condition, Integer escalateTo) {
        Action action = new Action();
        action.setId(id);
        action.setName(name);
        action.setEnabled(true);
        action.setActionType(ActionType.EMAIL);
        action.setOperationMode(OperationMode.ON_PROBLEM);
        action.setConditionJson(condition);
        action.setEscalateToActionId(escalateTo);
        if (escalateTo != null) {
            action.setEscalateAfterSeconds(300);
        }
        return action;
    }

    private static Monitor monitor(int id, String name, MonitorType type) {
        Monitor monitor = new Monitor();
        monitor.setId(id);
        monitor.setName(name);
        monitor.setMonitorType(type);
        monitor.setScopeType(type == MonitorType.LOG_EVENTS ? ScopeType.ALL : ScopeType.CHANNEL);
        monitor.setScopeId(type == MonitorType.LOG_EVENTS ? null : "c-1");
        monitor.setConfigJson("{}");
        return monitor;
    }

    private static ScopedServlet servlet(boolean restricted) {
        ScopedServlet servlet = mock(ScopedServlet.class, CALLS_REAL_METHODS);
        servlet.restricted = restricted;
        return servlet;
    }

    public static class ScopedServlet extends SentinelServlet {
        boolean restricted;
        public ScopedServlet() { super(null, null); }
        @Override protected boolean doesUserHaveChannelRestrictions() { return restricted; }
        @Override protected int getCurrentUserId() { return 42; }
    }
}
