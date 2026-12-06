/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mirth.connect.model.ServerEvent;
import com.mirth.connect.server.controllers.EventController;

import org.openintegrationengine.plugins.sentinel.server.log.LogMatchTestDatabase;
import org.openintegrationengine.plugins.sentinel.server.servlet.SentinelServlet;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.shared.model.Action;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.MonitorType;

/**
 * What an import does for a caller with channel restrictions, through the
 * servlet and the real services and Derby schema: every entry that is, names
 * or replaces a Log monitor or an action that can receive Log alerts is
 * skipped with one reason, the same reason as for an entry naming a monitor
 * this server doesn't have, entry by entry, while the rest of the document
 * imports.
 */
class RestrictedImportTest {

    private static final String R = ExportImportService.RESTRICTED_LOG_REASON;

    private LogMatchTestDatabase database;
    private MockedStatic<EventController> events;
    private MockedStatic<MaintenanceWindowService> windows;
    private Monitor log;

    @BeforeEach
    void setUp() throws Exception {
        database = new LogMatchTestDatabase();
        EventController eventController = mock(EventController.class);
        events = mockStatic(EventController.class);
        events.when(EventController::getInstance).thenReturn(eventController);
        org.mockito.Mockito.doNothing().when(eventController).dispatchEvent(any(ServerEvent.class));
        windows = mockStatic(MaintenanceWindowService.class);
        windows.when(MaintenanceWindowService::list).thenReturn(List.of());
        Monitor logMonitor = MonitorIdentityDatabaseTestSupport.monitor("Log errors", "{}", null);
        logMonitor.setMonitorType(MonitorType.LOG_EVENTS);
        log = MonitorService.create(logMonitor, 1);
        MonitorService.create(MonitorIdentityDatabaseTestSupport.monitor("Inactivity", "{}", null), 1);
        ActionService.create(MonitorIdentityDatabaseTestSupport.action("Log page",
                MonitorIdentityDatabaseTestSupport.condition("IN", String.valueOf(log.getId()))), 1);
        ActionService.create(MonitorIdentityDatabaseTestSupport.action("Log type page",
                "[{\"field\":\"MONITOR_TYPE\",\"operator\":\"=\",\"value\":\"LOG_EVENTS\"}]"), 1);
    }

    @AfterEach
    void tearDown() throws Exception {
        windows.close();
        events.close();
        database.close();
    }

    /**
     * The review's case: a MONITOR row naming a Log monitor was resolved
     * whatever its operator, so the answer told which Log monitor names exist.
     */
    @ParameterizedTest
    @ValueSource(strings = {"=", "!=", ">=", "IN", "~"})
    void aMonitorRowNamingALogMonitorIsSkippedExactlyAsOneNamingNoMonitor(String operator) {
        ObjectNode document = MonitorIdentityDatabaseTestSupport.document();
        document.putArray("actions")
                .add(MonitorIdentityDatabaseTestSupport.actionEntry("Names Log",
                        MonitorIdentityDatabaseTestSupport.condition(operator, "log ERRORS ")))
                .add(MonitorIdentityDatabaseTestSupport.actionEntry("Names nothing",
                        MonitorIdentityDatabaseTestSupport.condition(operator, "No such monitor")))
                .add(MonitorIdentityDatabaseTestSupport.actionEntry("Names a channel monitor",
                        MonitorIdentityDatabaseTestSupport.condition(operator, "Inactivity")));
        JsonNode result = importAs(true, document);
        assertEquals(R, reason(result, "Names Log"));
        assertEquals(R, reason(result, "Names nothing"));
        assertEquals("CREATED", outcome(result, "Names a channel monitor"));
        assertNull(MonitorIdentityDatabaseTestSupport.namedAction("Names Log"));
    }

    /**
     * The review's cases: a channel monitor named like a Log monitor, and one
     * suppressed by a Log monitor, were answered in words that named it a Log
     * monitor; a Log monitor entry refused the whole document.
     */
    @Test
    void monitorEntriesThatTouchALogMonitorAreSkippedWithTheSameReasonAndTheRestImports() {
        ObjectNode document = MonitorIdentityDatabaseTestSupport.document();
        ObjectNode logEntry = MonitorIdentityDatabaseTestSupport.monitorEntry("New Log monitor", "{}", null);
        logEntry.put("monitorType", "LOG_EVENTS");
        document.putArray("monitors")
                .add(MonitorIdentityDatabaseTestSupport.monitorEntry(" log errors", "{}", null))
                .add(MonitorIdentityDatabaseTestSupport.monitorEntry("Under Log", "{}", "Log errors"))
                .add(MonitorIdentityDatabaseTestSupport.monitorEntry("Under nothing", "{}", "No such monitor"))
                .add(logEntry)
                .add(MonitorIdentityDatabaseTestSupport.monitorEntry("Plain", "{}", "Inactivity"));
        JsonNode result = importAs(true, document);
        assertEquals(R, reason(result, " log errors"));
        assertEquals(R, reason(result, "Under Log"));
        assertEquals(R, reason(result, "Under nothing"));
        assertEquals(R, reason(result, "New Log monitor"));
        assertEquals("CREATED", outcome(result, "Plain"));
        assertEquals(MonitorType.LOG_EVENTS, MonitorIdentityDatabaseTestSupport.namedMonitor("Log errors").getMonitorType());

        // Control: without restrictions the Log monitor entry imports.
        JsonNode unrestricted = importAs(false, document);
        assertEquals("CREATED", outcome(unrestricted, "New Log monitor"));
    }

    /** Spellings the import's parser reads as a Log monitor, and an entry with no type. */
    @ParameterizedTest
    @ValueSource(strings = {"7", "\"7\"", "\" LOG_EVENTS\"", "\"LOG_EVENTS\"", "null"})
    void aLogMonitorEntryIsSkippedUnderAnySpellingTheImportReads(String monitorType) throws Exception {
        JsonNode document = Json.mapper().readTree("{\"schemaVersion\":2,\"monitors\":[{\"name\":\"Spelled\","
                + "\"monitorType\":" + monitorType + ",\"scopeType\":\"ALL\",\"severity\":\"HIGH\","
                + "\"enabled\":true,\"configJson\":\"{}\"}]}");
        assertEquals(R, reason(importAs(true, document), "Spelled"));
        assertNull(MonitorIdentityDatabaseTestSupport.namedMonitor("Spelled"));
    }

    /**
     * The review's case: a restricted caller's import was refused whole when
     * an action named a monitor the same document creates, or when the
     * document held an administrator's Log action, though independent entries
     * are meant to import.
     */
    @Test
    void theDocumentsOwnMonitorsResolveAndOneSkippedEntryLeavesTheRestToImport() {
        ObjectNode document = MonitorIdentityDatabaseTestSupport.document();
        document.putArray("monitors").add(MonitorIdentityDatabaseTestSupport.monitorEntry("New channel monitor",
                "{}", null));
        document.putArray("actions")
                .add(MonitorIdentityDatabaseTestSupport.actionEntry("Names the new one",
                        MonitorIdentityDatabaseTestSupport.condition("=", "New channel monitor")))
                .add(MonitorIdentityDatabaseTestSupport.actionEntry("Log page",
                        "[{\"field\":\"CHANNEL\",\"operator\":\"=\",\"value\":\"c-1\"}]"))
                .add(MonitorIdentityDatabaseTestSupport.actionEntry("Wants Log",
                        "[{\"field\":\"MONITOR_TYPE\",\"operator\":\"IN\",\"value\":[\"LOG_EVENTS\"]}]"));
        JsonNode result = importAs(true, document);
        assertEquals("CREATED", outcome(result, "New channel monitor"));
        assertEquals("CREATED", outcome(result, "Names the new one"));
        assertEquals(R, reason(result, "Log page"), "it would replace an action that receives Log alerts");
        assertEquals(R, reason(result, "Wants Log"));
        assertNotNull(MonitorIdentityDatabaseTestSupport.namedAction("Names the new one"));
        assertEquals(2, result.path("created").asInt(), "the monitor and one action");
    }

    /** Re-importing a restricted caller's own export: unchanged entries say so; the Log action is skipped. */
    @Test
    void reimportingTheirOwnExportReportsUnchangedEntriesAsUnchanged() {
        ObjectNode exported = ExportImportService.export(false);
        JsonNode result = importAs(true, exported);
        assertEquals("Already matches this server", reason(result, "Inactivity"));
        assertEquals("Already matches this server", reason(result, "Log type page"),
                "unchanged, so nothing about it is written or revealed");
        assertEquals(R, reason(result, "Log page"), "its Log monitor travels as an unresolved id");
        assertEquals(0, result.path("created").asInt() + result.path("updated").asInt());
        Action stored = MonitorIdentityDatabaseTestSupport.namedAction("Log page");
        assertEquals(MonitorIdentityDatabaseTestSupport.condition("IN", String.valueOf(log.getId())),
                stored.getConditionJson());
    }

    /** An import through the servlet, as a caller with or without channel restrictions. */
    private static JsonNode importAs(boolean restricted, JsonNode document) {
        Caller caller = mock(Caller.class, CALLS_REAL_METHODS);
        caller.restricted = restricted;
        try {
            return Json.mapper().readTree(caller.importConfiguration(Json.write(document)));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static String reason(JsonNode result, String name) {
        return entry(result, name).path("reason").asText();
    }

    private static String outcome(JsonNode result, String name) {
        return entry(result, name).path("outcome").asText();
    }

    private static JsonNode entry(JsonNode result, String name) {
        for (JsonNode entry : result.path("entries")) {
            if (name.equals(entry.path("name").asText())) {
                return entry;
            }
        }
        throw new AssertionError("no entry " + name + " in " + result);
    }

    /** The servlet as a caller with or without channel restrictions. */
    public static class Caller extends SentinelServlet {
        boolean restricted;

        public Caller() {
            super(null, null);
        }

        @Override
        protected boolean doesUserHaveChannelRestrictions() {
            return restricted;
        }

        @Override
        protected int getCurrentUserId() {
            return restricted ? 42 : 1;
        }
    }
}
