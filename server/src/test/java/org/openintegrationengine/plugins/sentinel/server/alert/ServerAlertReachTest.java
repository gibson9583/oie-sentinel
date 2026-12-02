/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.alert;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mockStatic;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.MockedStatic;

import org.openintegrationengine.plugins.sentinel.server.engine.ScopeResolver;
import org.openintegrationengine.plugins.sentinel.shared.model.Action;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertEvent;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertKind;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertStatus;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.MonitorType;
import org.openintegrationengine.plugins.sentinel.shared.model.Severity;
import org.openintegrationengine.plugins.sentinel.shared.model.SubjectType;

/**
 * The save-time check for users with channel restrictions is the
 * dispatcher's own rule: an action may be refused only if some Log monitor,
 * existing or one that could later get an id the action names, would reach
 * it (as an escalation target, where naming Log is all it takes), and must be
 * refused whenever one could. No database: the monitors are handed in.
 */
class ServerAlertReachTest {

    private static final int LOG_MONITOR = 8;
    private static final int OTHER_LOG_MONITOR = 12;
    private static final int CHANNEL_MONITOR = 9;
    private static final List<Monitor> MONITORS = List.of(monitor(LOG_MONITOR, MonitorType.LOG_EVENTS),
            monitor(OTHER_LOG_MONITOR, MonitorType.LOG_EVENTS), monitor(CHANNEL_MONITOR, MonitorType.INACTIVITY),
            monitor(3, MonitorType.ERROR_RATE));
    /** Ids no monitor has; a Log monitor created later could get any of them. */
    private static final int[] FUTURE_IDS = {20, 21, 99};

    static Stream<Arguments> conditions() {
        return Stream.of(
                Arguments.of("no conditions", false, null),
                Arguments.of("an empty condition list", false, "[]"),
                Arguments.of("a monitor type that is Log", true, row("MONITOR_TYPE", "=", "'LOG_EVENTS'")),
                Arguments.of("a padded field name", true, row(" MONITOR_TYPE\\t", "=", "'LOG_EVENTS'")),
                Arguments.of("a lower-case operator", true, row("monitor_type", "in", "['log_events']")),
                Arguments.of("an operator with a dotted capital I", false, row("MONITOR_TYPE", "İN", "['LOG_EVENTS']")),
                Arguments.of("a field with a dotless small i", false, row("monıtor_type", "=", "'LOG_EVENTS'")),
                Arguments.of("a value with a long s", false, row("MONITOR_TYPE", "=", "'LOG_EVENTſ'")),
                Arguments.of("Log among monitor types", true, row("MONITOR_TYPE", "IN", "['INACTIVITY','LOG_EVENTS']")),
                Arguments.of("= with a list", false, row("MONITOR_TYPE", "=", "['LOG_EVENTS']")),
                Arguments.of("a monitor type that is not Log", false, row("MONITOR_TYPE", "!=", "'INACTIVITY'")),
                Arguments.of("the Log monitor", true, row("MONITOR", "IN", "['9','8']")),
                Arguments.of("the Log monitor as a number", true, row("MONITOR", "=", "8")),
                Arguments.of("only a channel monitor", false, row("MONITOR", "=", "'9'")),
                Arguments.of("a monitor written with a leading zero", false, row("MONITOR", "=", "'08'")),
                Arguments.of("any monitor but a channel one", false, row("MONITOR", "!=", "'9'")),
                Arguments.of("a monitor id no monitor has yet", true, row("MONITOR", "=", "'99'")),
                Arguments.of("an import's unresolved monitor name", false, row("MONITOR", "=", "'Later'")),
                Arguments.of("a severity", false, row("SEVERITY", ">=", "'DISASTER'")),
                Arguments.of("a channel and the Log type", false,
                        "[" + inner("MONITOR_TYPE", "=", "'LOG_EVENTS'") + "," + inner("CHANNEL", "!=", "'c-1'") + "]"),
                Arguments.of("a channel row without an operator and the Log type", false,
                        "[" + inner("MONITOR_TYPE", "=", "'LOG_EVENTS'") + ",{'field':'CHANNEL','value':'c-1'}]"
                                .replace('\'', '"')),
                Arguments.of("a channel group row with an odd operator and the Log monitor", false,
                        "[" + inner("MONITOR", "=", "'8'") + "," + inner("CHANNEL_GROUP", "~", "'g'") + "]"),
                Arguments.of("an unreadable condition", false, "not json"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conditions")
    void theSaveCheckIsTheDispatchersRule(String shape, boolean couldReceive, String condition) {
        Action action = action(condition);
        assertEquals(couldReceive, ServerAlertReach.namesLog(action, MONITORS), shape);
        assertEquals(couldReceive, dispatcherCouldReach(action), shape + ", at dispatch");
    }

    /**
     * Over seeded random condition shapes (padded and oddly cased field
     * names and operators, missing operators, unknown fields, malformed rows,
     * channel rows with any operator, ids written every way), the save check
     * says "could receive a Log alert" exactly when the dispatcher would
     * reach the action from some Log monitor, and directly matching one
     * implies it.
     */
    @Test
    void theSaveCheckAndTheDispatcherAgreeOnGeneratedConditions() {
        Random random = new Random(20_261_201L);
        int couldReceive = 0;
        try (MockedStatic<ScopeResolver> scope = mockStatic(ScopeResolver.class)) {
            scope.when(() -> ScopeResolver.strictGroupChannelIds(anyString())).thenReturn(Set.of("c-1"));
            scope.when(() -> ScopeResolver.strictTagChannelIds(anyString())).thenReturn(Set.of("c-1"));
            for (int n = 0; n < 5_000; n++) {
                Action action = action(randomCondition(random));
                boolean reach = dispatcherCouldReach(action);
                assertEquals(reach, ServerAlertReach.namesLog(action, MONITORS), action.getConditionJson());
                if (dispatcherCouldMatch(action)) {
                    assertTrue(reach, "matches directly but not as a target: " + action.getConditionJson());
                }
                couldReceive += reach ? 1 : 0;
            }
        }
        assertTrue(couldReceive > 50 && couldReceive < 4_950, "both answers occur: " + couldReceive);
    }

    /** Whether some Log monitor's alert, from an existing or a future id, would reach the action as a target. */
    private static boolean dispatcherCouldReach(Action action) {
        for (AlertPayload payload : logPayloads()) {
            if (ActionConditionMatcher.namesLog(action, payload)) {
                return true;
            }
        }
        return false;
    }

    /** Whether some Log alert would match the action's conditions directly. */
    private static boolean dispatcherCouldMatch(Action action) {
        for (AlertPayload payload : logPayloads()) {
            for (String eventType : List.of("PROBLEM", "RESOLVED", "NOTIFICATION")) {
                if (ActionConditionMatcher.matches(action, payload.copy(eventType, "m"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<AlertPayload> logPayloads() {
        List<AlertPayload> payloads = new ArrayList<>();
        for (Monitor monitor : MONITORS) {
            if (monitor.getMonitorType() == MonitorType.LOG_EVENTS) {
                payloads.add(logAlert(monitor));
            }
        }
        for (int id : FUTURE_IDS) {
            payloads.add(logAlert(monitor(id, MonitorType.LOG_EVENTS)));
        }
        return payloads;
    }

    private static final String[] FIELDS = {"MONITOR_TYPE", "monitor_type", " MONITOR_TYPE", "MONITOR_TYPE\t",
            "MONİTOR_TYPE", "MONITOR", " monitor ", "monıtor", "CHANNEL", " channel", "CHANNEL_GROUP",
            "channel_tag", "SEVERITY", "EVENT_TYPE", "COLOR", "", null};
    private static final String[] OPERATORS = {"=", "IN", "in", " In ", "İN", "ın", "!=", ">=", "~", "",
            null};
    private static final String[] VALUES = {"'LOG_EVENTS'", "'log_events'", "' LOG_EVENTS '", "'LOG_EVENTſ'",
            "['LOG_EVENTS']", "['INACTIVITY','LOG_EVENTS']", "'INACTIVITY'", "'8'", "8", "' 8 '", "'08'", "'12'",
            "['9','12']", "'9'", "['3']", "'20'", "99", "'Later'", "'c-1'", "['c-1']", "'HIGH'", "'PROBLEM'",
            "'NOTIFICATION'", "null", "[]", "{}"};

    private static String randomCondition(Random random) {
        int roll = random.nextInt(40);
        if (roll == 0) {
            return null;
        }
        if (roll == 1) {
            return "not json";
        }
        if (roll == 2) {
            return "{\"field\":\"MONITOR_TYPE\"}";
        }
        StringBuilder json = new StringBuilder("[");
        int rows = random.nextInt(4);
        for (int i = 0; i < rows; i++) {
            if (i > 0) {
                json.append(',');
            }
            if (random.nextInt(25) == 0) {
                json.append(random.nextBoolean() ? "\"MONITOR_TYPE\"" : "[1]");
                continue;
            }
            json.append('{');
            String field = FIELDS[random.nextInt(FIELDS.length)];
            String operator = OPERATORS[random.nextInt(OPERATORS.length)];
            List<String> parts = new ArrayList<>();
            if (field != null) {
                parts.add("\"field\":" + quoted(field));
            }
            if (operator != null) {
                parts.add("\"operator\":" + quoted(operator));
            }
            parts.add("\"value\":" + VALUES[random.nextInt(VALUES.length)].replace('\'', '"'));
            json.append(String.join(",", parts)).append('}');
        }
        return json.append(']').toString();
    }

    private static String quoted(String text) {
        return "\"" + text.replace("\t", "\\t") + "\"";
    }

    private static Action action(String condition) {
        Action action = new Action();
        action.setId(1);
        action.setName("action");
        action.setConditionJson(condition);
        return action;
    }

    private static AlertPayload logAlert(Monitor monitor) {
        AlertEvent event = new AlertEvent();
        event.setId(1L);
        event.setMonitorId(monitor.getId());
        event.setSubjectType(SubjectType.SERVER);
        event.setKind(AlertKind.PROBLEM);
        event.setSeverity(Severity.DISASTER);
        event.setStatus(AlertStatus.PROBLEM);
        event.setOpenedTime(Instant.parse("2026-11-30T12:00:00Z"));
        return AlertPayload.of(event, monitor, "PROBLEM");
    }

    private static String row(String field, String operator, String value) {
        return "[" + inner(field, operator, value) + "]";
    }

    private static String inner(String field, String operator, String value) {
        return ("{'field':'" + field + "','operator':'" + operator + "','value':" + value + "}").replace('\'', '"');
    }

    private static Monitor monitor(int id, MonitorType type) {
        Monitor monitor = new Monitor();
        monitor.setId(id);
        monitor.setName("monitor " + id);
        monitor.setMonitorType(type);
        return monitor;
    }
}
