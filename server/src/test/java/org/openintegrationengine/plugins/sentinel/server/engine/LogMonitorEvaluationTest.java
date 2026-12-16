/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import com.fasterxml.jackson.databind.JsonNode;
import com.mirth.connect.server.controllers.ConfigurationController;

import org.openintegrationengine.plugins.sentinel.server.alert.ActionDispatcher;
import org.openintegrationengine.plugins.sentinel.server.alert.AlertPayload;
import org.openintegrationengine.plugins.sentinel.server.db.AlertEventRepository;
import org.openintegrationengine.plugins.sentinel.server.db.LeaseFence;
import org.openintegrationengine.plugins.sentinel.server.db.MaintenanceWindowRepository;
import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;
import org.openintegrationengine.plugins.sentinel.server.db.MatchSampleRepository;
import org.openintegrationengine.plugins.sentinel.server.db.MonitorRepository;
import org.openintegrationengine.plugins.sentinel.server.db.NodeLeaseRepository;
import org.openintegrationengine.plugins.sentinel.server.db.TriggerStateRepository;
import org.openintegrationengine.plugins.sentinel.server.evaluate.EvaluationOutcome;
import org.openintegrationengine.plugins.sentinel.server.evaluate.LogEventsEvaluator;
import org.openintegrationengine.plugins.sentinel.server.log.LogMatchTestDatabase;
import org.openintegrationengine.plugins.sentinel.server.log.LogNotifications;
import org.openintegrationengine.plugins.sentinel.server.service.ProblemService;
import org.openintegrationengine.plugins.sentinel.server.service.SentinelAuditLog;
import org.openintegrationengine.plugins.sentinel.server.service.SettingsService;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.shared.SentinelServletInterface;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertEvent;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertKind;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertStatus;
import org.openintegrationengine.plugins.sentinel.shared.model.MaintenanceWindow;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.MonitorType;
import org.openintegrationengine.plugins.sentinel.shared.model.ScopeType;
import org.openintegrationengine.plugins.sentinel.shared.model.SentinelSettings;
import org.openintegrationengine.plugins.sentinel.shared.model.Severity;
import org.openintegrationengine.plugins.sentinel.shared.model.SubjectType;
import org.openintegrationengine.plugins.sentinel.shared.model.TriggerState;
import org.openintegrationengine.plugins.sentinel.shared.model.TriggerStatus;
import org.openintegrationengine.plugins.sentinel.shared.model.WindowMode;
import org.openintegrationengine.plugins.sentinel.shared.model.WindowRepeat;

/**
 * A Log monitor through TriggerEvaluatorJob on the real Derby schema and
 * mapper: its problems, its clear modes and its notification outcome. Only the
 * dispatcher and the engine's channel lookups are replaced. Tests use the
 * real evaluator or script verdicts to exercise specific transitions.
 */
class LogMonitorEvaluationTest {

    private static final Instant NOW = Instant.parse("2026-11-21T12:00:00Z");
    /** A real 36-character id: channel_id is CHAR(36), so a short one would come back padded. */
    private static final String CHANNEL = "00000000-0000-0000-0000-0000000000c1";
    private static final String OUTCOME_CHANGED =
            "Monitor outcome changed to notifications; this problem is no longer evaluated";

    private LogMatchTestDatabase database;
    private MockedStatic<ActionDispatcher> dispatch;
    private MockedStatic<ScopeResolver> scope;
    private final List<AlertPayload> opened = new ArrayList<>();
    private final List<AlertPayload> repeated = new ArrayList<>();
    private final List<AlertPayload> resolved = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        database = new LogMatchTestDatabase();
        dispatch = mockStatic(ActionDispatcher.class);
        dispatch.when(() -> ActionDispatcher.onAlertOpened(any(), any()))
                .thenAnswer(call -> opened.add(call.getArgument(1)));
        dispatch.when(() -> ActionDispatcher.onRepeatCheck(any(), any()))
                .thenAnswer(call -> repeated.add(call.getArgument(1)));
        dispatch.when(() -> ActionDispatcher.onAlertResolved(any(), any()))
                .thenAnswer(call -> resolved.add(call.getArgument(1)));
        scope = mockStatic(ScopeResolver.class);
        scope.when(() -> ScopeResolver.channelName(anyString())).thenAnswer(call -> "name of " + call.getArgument(0));
        scope.when(() -> ScopeResolver.resolveStartedChannelSet(any())).thenAnswer(call -> new ScopeResolver.ChannelResolution());
        scope.when(() -> ScopeResolver.strictGroupChannelIds(anyString())).thenReturn(Set.of("c-1"));
        scope.when(() -> ScopeResolver.strictTagChannelIds(anyString())).thenReturn(Set.of("c-1"));
    }

    @AfterEach
    void tearDown() throws Exception {
        scope.close();
        dispatch.close();
        database.close();
    }

    @Test
    void aLogProblemOpensStaysOpenThroughAGapAndClearsOnACoveredCompleteOk() throws Exception {
        Monitor monitor = database.logMonitor("Log errors", "{\"threshold\":2,\"includeMatches\":true}");

        samples(monitor, sample("node-a", NOW.minusSeconds(290), 1, matches("node-a", NOW.minusSeconds(291))),
                sample("node-b", NOW.minusSeconds(5), 1, matches("node-b", NOW.minusSeconds(6))));
        TriggerEvaluatorJob.evaluateMonitor(monitor, NOW);
        TriggerState state = logState(monitor);
        assertEquals(TriggerStatus.PROBLEM, state.getState());
        assertEquals(SubjectType.SERVER, state.getSubjectType());
        assertNull(state.getChannelId());
        assertNull(state.getMetadataId());
        AlertEvent event = AlertEventRepository.getAlertEvent(state.getOpenAlertEventId());
        assertEquals(SubjectType.SERVER, event.getSubjectType());
        assertNull(event.getChannelId());
        assertFalse(event.isSuppressed());
        assertEquals("2 matching log lines in the last 300s (at least 2)", event.getMessage());
        assertEquals(2, details(event).path("perNode").size());
        assertEquals(1, opened.size());
        assertEquals("Log", opened.get(0).getChannelName());
        assertEquals("node-a", opened.get(0).getMatches().get(0).node());

        // Still breaching, in a window that moved: the same problem takes the new evaluation and gets a
        // still-open pass.
        samples(monitor, sample("node-a", NOW.plusSeconds(15), 1, null), sample("node-b", NOW.plusSeconds(15), 0, null));
        TriggerEvaluatorJob.evaluateMonitor(monitor, NOW.plusSeconds(20));
        assertEquals(event.getId(), logState(monitor).getOpenAlertEventId());
        assertEquals(1, events(monitor, AlertKind.PROBLEM).size());
        assertEquals(NOW.plusSeconds(20).toString(), details(event).path("lastBreach").asText());
        assertEquals(1, repeated.size());

        // No node reports: nothing new is judged, so nothing is counted, and the open problem still gets
        // its still-open pass.
        TriggerEvaluatorJob.evaluateMonitor(monitor, NOW.plusSeconds(400));
        assertEquals(TriggerStatus.PROBLEM, logState(monitor).getState());
        assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(event.getId()).getStatus());
        assertEquals(2, repeated.size());

        // node-a reports again. Every window ending since the last judged end is judged, those reaching
        // back over it included, and they still hold the two lines 20 seconds apart: the problem takes a
        // fresh breach. The next evaluation's windows are quiet and node-a's alone: OK.
        List<MatchSample> covering = new ArrayList<>();
        for (int at = 370; at <= 730; at += 30) {
            covering.add(sample("node-a", NOW.plusSeconds(at), 0, null));
        }
        samples(monitor, covering.toArray(new MatchSample[0]));
        TriggerEvaluatorJob.evaluateMonitor(monitor, NOW.plusSeconds(700));
        assertEquals(TriggerStatus.PROBLEM, logState(monitor).getState());
        JsonNode judged = Json.mapper().readTree(logState(monitor).getLastValueJson());
        assertEquals(NOW.plusSeconds(15).toString(), judged.path("spanStart").asText(),
                "from the end the breach judged through");
        assertEquals(NOW.plusSeconds(700).toString(), details(event).path("lastBreach").asText());
        TriggerEvaluatorJob.evaluateMonitor(monitor, NOW.plusSeconds(730));
        assertEquals(TriggerStatus.OK, logState(monitor).getState());
        assertNull(logState(monitor).getOpenAlertEventId());
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(event.getId()).getStatus());
        assertEquals(List.of("Log"), resolved.stream().map(AlertPayload::getChannelName).toList());
        assertEquals(1, TriggerStateRepository.listTriggerStatesByMonitor(monitor.getId()).size());
    }

    @Test
    void theSameProblemAndItsRepeatReportTheLatestBreachingWindow() throws Exception {
        Monitor monitor = database.logMonitor("Log errors", "{\"threshold\":2}");
        samples(monitor, sample("node-a", NOW.minusSeconds(5), 2, null));
        TriggerEvaluatorJob.evaluateMonitor(monitor, NOW);
        long id = logState(monitor).getOpenAlertEventId();
        assertTrue(opened.get(0).getMessage().startsWith("2 matching log lines "));

        samples(monitor, sample("node-a", NOW.plusSeconds(15), 18, null));
        TriggerEvaluatorJob.evaluateMonitor(monitor, NOW.plusSeconds(20));
        AlertEvent event = AlertEventRepository.getAlertEvent(id);
        assertEquals(id, logState(monitor).getOpenAlertEventId());
        assertEquals(1, repeated.size());
        assertTrue(event.getMessage().startsWith("20 matching log lines "));
        assertEquals(20, details(event).path("count").asInt());
        assertEquals(event.getMessage(), repeated.get(0).getMessage());
        assertEquals(20, Json.mapper().readTree(repeated.get(0).getValueJson()).path("count").asInt());
    }

    @Test
    void aLiveCollectorWithoutRecentRowsNeitherOpensAQuietProblemNorClearsAnErrorProblem() throws Exception {
        Monitor quiet = database.logMonitor("Missing heartbeat",
                "{\"condition\":\"AT_MOST\",\"threshold\":0,\"windowSeconds\":60}");
        Monitor errors = database.logMonitor("Log errors", "{\"threshold\":1,\"windowSeconds\":60}");
        for (String node : List.of("node-a", "node-b")) {
            assertTrue(NodeLeaseRepository.refreshNodePresence("sentinel-presence-" + node, node, 90, Map.of(),
                    () -> true));
        }
        for (Monitor monitor : List.of(quiet, errors)) {
            samples(monitor, sample("node-b", NOW, 1, null));
            List<MatchSample> covering = new ArrayList<>();
            for (int at = -60; at <= 270; at += 30) {
                covering.add(sample("node-a", NOW.plusSeconds(at), 0, null));
            }
            samples(monitor, covering.toArray(new MatchSample[0]));
            TriggerEvaluatorJob.evaluateMonitor(monitor, NOW);
        }
        long errorId = logState(errors).getOpenAlertEventId();

        for (long tick : List.of(181L, 241L)) {
            TriggerEvaluatorJob.evaluateMonitor(quiet, NOW.plusSeconds(tick));
            TriggerEvaluatorJob.evaluateMonitor(errors, NOW.plusSeconds(tick));
        }
        // Both evaluations now read a range that excludes node-b's only sample.
        JsonNode quietValue = Json.mapper().readTree(logState(quiet).getLastValueJson());
        assertEquals(1, quietValue.path("perNode").size());
        assertEquals("INSUFFICIENT_DATA", quietValue.path("verdict").asText());
        assertEquals(List.of(), events(quiet, AlertKind.PROBLEM));
        assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(errorId).getStatus());

        try (var connection = database.connection(); var sql = connection.createStatement()) {
            assertEquals(1, sql.executeUpdate("UPDATE sentinel_node_lease SET expires_time = CURRENT_TIMESTAMP "
                    + "WHERE lease_name = 'sentinel-presence-node-b'"));
        }
        assertEquals(Set.of("node-a"), NodeLeaseRepository.listActiveSentinelNodeIds());
        TriggerEvaluatorJob.evaluateMonitor(quiet, NOW.plusSeconds(271));
        TriggerEvaluatorJob.evaluateMonitor(errors, NOW.plusSeconds(271));
        assertEquals(1, events(quiet, AlertKind.PROBLEM).size());
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(errorId).getStatus());
    }

    @Test
    void recoveryProvesACrossNodeBreachWithoutCountingItAgainOnRetry() throws Exception {
        Monitor monitor = database.logMonitor("Log errors", "{\"threshold\":2,\"windowSeconds\":60,\"includeMatches\":true}");
        for (String node : List.of("node-a", "node-b")) {
            assertTrue(NodeLeaseRepository.refreshNodePresence("sentinel-presence-" + node, node, 90, Map.of(),
                    () -> true));
        }
        Instant firstLine = NOW.minusSeconds(70);
        Instant secondLine = NOW.minusSeconds(68);
        samples(monitor, sample("node-b", NOW.minusSeconds(90), 0, null),
                sample("node-a", firstLine.plusSeconds(1), 1, matches("node-a", firstLine)), sample("node-a", NOW, 0, null));
        TriggerEvaluatorJob.evaluateMonitor(monitor, NOW.minusSeconds(61));
        TriggerEvaluatorJob.evaluateMonitor(monitor, NOW);
        assertEquals(List.of(), events(monitor, AlertKind.PROBLEM));

        Instant recovered = NOW.plusSeconds(3);
        samples(monitor, new MatchSample(null, "node-b", 0, null, recovered, 1, matches("node-b", secondLine), true,
                "{\"" + secondLine.getEpochSecond() + "\":1}"));
        TriggerEvaluatorJob.evaluateMonitor(monitor, recovered);
        TriggerState state = logState(monitor);
        long id = state.getOpenAlertEventId();
        JsonNode observed = details(AlertEventRepository.getAlertEvent(id));
        assertEquals(2, observed.path("count").asInt());
        assertEquals(2, observed.path("matches").size());
        assertEquals(0, observed.path("windows").asInt(), "the normal window cursor did not move");
        assertTrue(observed.path("lateBreach").asBoolean());
        assertFalse(observed.has("countRowsThrough"));
        assertTrue(Json.mapper().readTree(state.getLastValueJson()).has("countRowsThrough"));

        TriggerEvaluatorJob.evaluateMonitor(monitor, recovered.plusSeconds(1));
        assertEquals(state.getLastValueJson(), logState(monitor).getLastValueJson());
        assertEquals(1, events(monitor, AlertKind.PROBLEM).size());
        assertEquals(1, opened.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"PROBLEM", "NOTIFICATION"})
    void triggerStateKeepsCountsAndCursorWhileOnlySamplesAndAlertsKeepMatchedLines(String outcome) throws Exception {
        Monitor monitor = database.logMonitor("Log errors", "{\"outcome\":\"" + outcome
                + "\",\"threshold\":2,\"windowSeconds\":60,\"includeMatches\":true}");
        Instant saved = NOW.minusSeconds(120);
        monitor.setUpdatedTime(saved);
        AlertKind kind = AlertKind.valueOf(outcome);
        for (int at = -120; at < 0; at += 30) {
            samples(monitor, sample("node-a", NOW.plusSeconds(at), 0, null));
        }
        TriggerEvaluatorJob.evaluateMonitor(monitor, NOW.minusSeconds(60));

        samples(monitor, sample("node-a", NOW, 1, matches("node-a", NOW.minusSeconds(1))));
        TriggerEvaluatorJob.evaluateMonitor(monitor, NOW);
        TriggerState below = logState(monitor);
        assertEquals(TriggerStatus.OK, below.getState());
        JsonNode belowValue = Json.mapper().readTree(below.getLastValueJson());
        assertEquals(1, belowValue.path("count").asInt());
        assertFalse(belowValue.has("matches"));
        assertEquals(List.of(), events(monitor, kind));

        Instant lastSample = NOW.plusSeconds(30);
        samples(monitor, sample("node-a", lastSample, 1, matches("node-a", lastSample.minusSeconds(1))));
        TriggerEvaluatorJob.evaluateMonitor(monitor, lastSample);
        TriggerState fired = logState(monitor);
        assertEquals(TriggerStatus.PROBLEM, fired.getState());
        JsonNode stateValue = Json.mapper().readTree(fired.getLastValueJson());
        assertEquals(2, stateValue.path("count").asInt());
        assertEquals(lastSample.toString(), stateValue.path("judgedThrough").asText());
        assertEquals(saved.toString(), stateValue.path("savedAt").asText());
        assertTrue(stateValue.path("countRowsThrough").has("node-a"));
        assertFalse(stateValue.has("matches"));
        List<AlertEvent> alerts = events(monitor, kind);
        assertEquals(1, alerts.size());
        assertEquals(2, details(alerts.get(0)).path("matches").size());
        assertEquals(2, opened.get(0).getMatches().size());

        Instant cutoff = lastSample.plusSeconds(1);
        assertEquals(6, MatchSampleRepository.deleteSamplesOlderThan(cutoff, LeaseFence.unmanaged()));
        if (kind == AlertKind.NOTIFICATION) {
            assertEquals(1, AlertEventRepository.deleteResolvedAlertEventsOlderThan(cutoff));
        }
        assertEquals(stateValue, Json.mapper().readTree(logState(monitor).getLastValueJson()));
    }

    @Test
    void aManualProblemStaysOpenOnOkUntilAPersonResolvesIt() {
        Monitor monitor = database.logMonitor("Log errors", "{\"clearMode\":\"MANUAL\"}");
        evaluate(monitor, NOW, breach(NOW));
        long id = logState(monitor).getOpenAlertEventId();

        evaluate(monitor, NOW.plusSeconds(60), ok());
        evaluate(monitor, NOW.plusSeconds(3600), ok());
        assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(id).getStatus());
        assertEquals(TriggerStatus.OK, logState(monitor).getState());
        assertEquals(2, repeated.size(), "a held problem keeps its still-open pass");

        evaluate(monitor, NOW.plusSeconds(3660), breach(NOW.plusSeconds(3660)));
        assertEquals(1, events(monitor, AlertKind.PROBLEM).size(), "a new breach adds to the held problem");

        try (MockedStatic<SentinelAuditLog> audit = mockStatic(SentinelAuditLog.class)) {
            ProblemService.resolve(id, null, 1);
        }
        evaluate(monitor, NOW.plusSeconds(3720), ok());
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(id).getStatus());
        assertNull(logState(monitor).getOpenAlertEventId());
        assertEquals(1, events(monitor, AlertKind.PROBLEM).size());
    }

    @Test
    void aTimeoutProblemClearsOnOkOnlyOnceTheTimeSinceItsLastBreachIsUp() throws Exception {
        Monitor monitor = database.logMonitor("Log errors", "{\"clearMode\":\"TIMEOUT\",\"clearAfterSeconds\":600}");
        evaluate(monitor, NOW, breach(NOW));
        long id = logState(monitor).getOpenAlertEventId();
        evaluate(monitor, NOW.plusSeconds(60), breach(NOW.plusSeconds(60)));
        assertEquals(1, events(monitor, AlertKind.PROBLEM).size());
        assertEquals(NOW.plusSeconds(60).toString(),
                details(AlertEventRepository.getAlertEvent(id)).path("lastBreach").asText(), "the details were rewritten");

        evaluate(monitor, NOW.plusSeconds(659), ok());
        assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(id).getStatus(),
                "600 seconds after the first breach but not after the last");
        evaluate(monitor, NOW.plusSeconds(660), ok());
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(id).getStatus());
        assertEquals(1, resolved.size());
    }

    @Test
    void aFreshBreachExtendsAHeldTimeoutProblemBeforeTheOpeningThresholdIsCounted() throws Exception {
        Monitor monitor = database.logMonitor("Log errors", "{\"clearMode\":\"TIMEOUT\",\"clearAfterSeconds\":180}");
        monitor.setMinConsecutiveBreaches(2);
        evaluate(monitor, NOW, breach(NOW));
        evaluate(monitor, NOW.plusSeconds(60), breach(NOW.plusSeconds(60)));
        long id = logState(monitor).getOpenAlertEventId();
        evaluate(monitor, NOW.plusSeconds(120), ok());
        evaluate(monitor, NOW.plusSeconds(180), ok());
        assertEquals(TriggerStatus.OK, logState(monitor).getState(), "held open by its timeout");

        // One breach, under the two it takes to open a problem: it is still the open problem's last breach.
        evaluate(monitor, NOW.plusSeconds(240), breach(NOW.plusSeconds(240)));
        evaluate(monitor, NOW.plusSeconds(300), ok());
        evaluate(monitor, NOW.plusSeconds(419), ok());
        assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(id).getStatus(),
                "180 seconds after the breach at 60 but not after the breach at 240");
        assertEquals(NOW.plusSeconds(240).toString(),
                details(AlertEventRepository.getAlertEvent(id)).path("lastBreach").asText());
        evaluate(monitor, NOW.plusSeconds(420), ok());
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(id).getStatus());
        assertEquals(1, events(monitor, AlertKind.PROBLEM).size());
        assertEquals(1, resolved.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"MANUAL", "TIMEOUT"})
    void aHeldProblemKeepsRepeatAndEscalationChecksWhileTheBreachCountRebuilds(String clearMode) throws Exception {
        database.setting("evaluator.interval.seconds", 30);
        Monitor monitor = database.logMonitor("Log errors", "{\"clearMode\":\"" + clearMode
                + "\",\"clearAfterSeconds\":600,\"windowSeconds\":30,\"threshold\":1}");
        monitor.setUpdatedTime(NOW.minusSeconds(1));
        monitor.setMinConsecutiveBreaches(4);
        for (int tick = 0; tick <= 7; tick++) {
            Instant time = NOW.plusSeconds(30L * tick);
            samples(monitor, sample("node-a", time, tick >= 1 && tick <= 4 ? 1 : 0, null));
            TriggerEvaluatorJob.evaluateMonitor(monitor, time.plusSeconds(2));
            if (tick < 4) {
                assertTrue(repeated.isEmpty(), "only a problem that's already open gets a repeat check");
            }
        }
        TriggerState held = logState(monitor);
        assertEquals(TriggerStatus.OK, held.getState());
        assertEquals(0, held.getConsecutiveBreachCount());
        long id = held.getOpenAlertEventId();
        int passes = repeated.size();

        for (int tick = 8; tick <= 11; tick++) {
            Instant time = NOW.plusSeconds(30L * tick);
            Instant checked = time.plusSeconds(2);
            samples(monitor, sample("node-a", time, 1, null));
            TriggerEvaluatorJob.evaluateMonitor(monitor, checked);
            TriggerState state = logState(monitor);
            assertEquals(id, state.getOpenAlertEventId());
            assertEquals(tick - 7, state.getConsecutiveBreachCount());
            assertEquals(tick == 11 ? TriggerStatus.PROBLEM : TriggerStatus.OK, state.getState());
            assertEquals(++passes, repeated.size(), "the existing alert gets one check on this tick");
            assertEquals(checked.toString(), Json.mapper().readTree(repeated.get(passes - 1).getValueJson())
                    .path("lastBreach").asText());
        }
        assertEquals(1, opened.size());
        assertEquals(1, events(monitor, AlertKind.PROBLEM).size());
    }

    @Test
    void aBreachThatAdoptsTheHeldProblemAgainUpdatesItOnce() {
        Monitor monitor = database.logMonitor("Log errors", "{\"clearMode\":\"TIMEOUT\",\"clearAfterSeconds\":600}");
        monitor.setMinConsecutiveBreaches(2);
        evaluate(monitor, NOW, breach(NOW));
        evaluate(monitor, NOW.plusSeconds(60), breach(NOW.plusSeconds(60)));
        long id = logState(monitor).getOpenAlertEventId();
        evaluate(monitor, NOW.plusSeconds(120), ok());
        evaluate(monitor, NOW.plusSeconds(180), breach(NOW.plusSeconds(180)));

        try (MockedStatic<AlertEventRepository> alerts = mockStatic(AlertEventRepository.class, CALLS_REAL_METHODS)) {
            evaluate(monitor, NOW.plusSeconds(240), breach(NOW.plusSeconds(240)));
            assertEquals(TriggerStatus.PROBLEM, logState(monitor).getState(), "the second breach adopts it again");
            alerts.verify(() -> AlertEventRepository.updateAlertEventDetails(anyLong(), anyString(), anyString()),
                    times(1));
        }
        assertEquals(1, events(monitor, AlertKind.PROBLEM).size());
        assertEquals(id, (long) logState(monitor).getOpenAlertEventId());
    }

    @Test
    void oneEvaluatorTickReadsTheSettingsOnceForAllLogMonitors() {
        Monitor errors = database.logMonitor("errors", "{}");
        Monitor warnings = database.logMonitor("warnings", "{\"minLevel\": \"WARN\"}");
        try (MockedStatic<SettingsService> settings = mockStatic(SettingsService.class, CALLS_REAL_METHODS);
                MockedStatic<LogEventsEvaluator> evaluator = mockStatic(LogEventsEvaluator.class, CALLS_REAL_METHODS)) {
            new TriggerEvaluatorJob().execute(null);
            settings.verify(SettingsService::readLogWindowSettings, times(1));
            settings.verify(SettingsService::get, never());
            for (Monitor monitor : List.of(errors, warnings)) {
                evaluator.verify(() -> LogEventsEvaluator.evaluate(
                        org.mockito.ArgumentMatchers.argThat((Monitor m) -> m.getId().equals(monitor.getId())),
                        any(), any(), any()), times(1));
            }
        }
    }

    @Test
    void missingAndInvalidLogWindowPropertiesUseDefaultsAfterASuccessfulRead() {
        database.setting("collector.interval.seconds", 45);
        database.setting("evaluator.interval.seconds", "bad");
        SentinelSettings read = SettingsService.readLogWindowSettings();
        SentinelSettings defaults = new SentinelSettings();
        assertEquals(45, read.getCollectorIntervalSeconds());
        assertEquals(defaults.getEvaluatorIntervalSeconds(), read.getEvaluatorIntervalSeconds());
        assertEquals(defaults.getSampleRetentionDays(), read.getSampleRetentionDays());
    }

    @Test
    void anUnreadableSettingsTableCannotWidenTheWindowOrConsumeCountsBeforeRecovery() throws Exception {
        database.setting("evaluator.interval.seconds", 30);
        Monitor monitor = database.logMonitor("Log errors", "{\"windowSeconds\":30,\"threshold\":2}");
        monitor.setUpdatedTime(NOW.minusSeconds(120));
        MonitorRepository.updateMonitor(monitor);
        samples(monitor, sample("node-a", NOW.minusSeconds(30), 0, null), sample("node-a", NOW, 0, null),
                new MatchSample(null, "node-a", 0, null, NOW.plusSeconds(29), 1, null, true,
                        "{\"" + NOW.plusSeconds(5).getEpochSecond() + "\":1}"));
        TriggerEvaluatorJob.evaluateMonitor(monitor, NOW.plusSeconds(35));
        TriggerState prior = logState(monitor);
        assertEquals(30, Json.mapper().readTree(prior.getLastValueJson()).path("windowSeconds").asInt());
        samples(monitor, new MatchSample(null, "node-a", 0, null, NOW.plusSeconds(59), 1, null, true,
                "{\"" + NOW.plusSeconds(45).getEpochSecond() + "\":1}"));

        // The engine controller cannot distinguish an unavailable table from a missing property.
        when(ConfigurationController.getInstance().getProperty(
                SentinelServletInterface.PLUGIN_POINT, "evaluator.interval.seconds")).thenReturn(null);
        try (var connection = database.connection(); var sql = connection.createStatement()) {
            sql.execute("RENAME TABLE CONFIGURATION TO unavailable_settings");
            try {
                TriggerEvaluatorJob.evaluateMonitor(monitor, NOW.plusSeconds(65));
                assertEquals(prior.getLastValueJson(), logState(monitor).getLastValueJson());
                assertEquals(prior.getLastEvaluatedTime(), logState(monitor).getLastEvaluatedTime());
                assertTrue(events(monitor, AlertKind.PROBLEM).isEmpty());
            } finally {
                sql.execute("RENAME TABLE unavailable_settings TO CONFIGURATION");
            }
        }

        TriggerEvaluatorJob.evaluateMonitor(monitor, NOW.plusSeconds(66));
        JsonNode recovered = Json.mapper().readTree(logState(monitor).getLastValueJson());
        assertEquals(30, recovered.path("windowSeconds").asInt());
        assertEquals(1, recovered.path("count").asLong());
        assertEquals(NOW.plusSeconds(59).toString(), recovered.path("judgedThrough").asText());
        assertTrue(events(monitor, AlertKind.PROBLEM).isEmpty());
    }

    @Test
    void aFailedSettingsReadSkipsWindowJudgingButContinuesTheOtherWorkInTheTick() throws Exception {
        Monitor repeat = database.logMonitor("Repeating errors", "{\"clearMode\":\"MANUAL\"}");
        Monitor timeout = database.logMonitor("Expiring errors", "{\"clearMode\":\"TIMEOUT\",\"clearAfterSeconds\":60}");
        Monitor each = database.logMonitor("Individual errors", "{}");
        Monitor channel = database.logMonitor("Channel monitor", "{}");
        channel.setMonitorType(MonitorType.INACTIVITY);
        MonitorRepository.updateMonitor(channel);
        Instant openedAt = Instant.now().minusSeconds(120);
        for (Monitor monitor : List.of(repeat, timeout, each)) {
            evaluate(monitor, openedAt, breach(openedAt));
        }
        configure(each, "{\"condition\":\"EACH\",\"outcome\":\"NOTIFICATION\"}");
        TriggerState kept = logState(repeat);
        Long timeoutId = logState(timeout).getOpenAlertEventId();
        Long eachId = logState(each).getOpenAlertEventId();
        int repeatChecks = repeated.size();
        try (var connection = database.connection(); var sql = connection.createStatement();
                var settings = mockStatic(SettingsService.class, CALLS_REAL_METHODS);
                var evaluator = mockStatic(LogEventsEvaluator.class, CALLS_REAL_METHODS);
                var alerts = mockStatic(AlertEventRepository.class, CALLS_REAL_METHODS)) {
            sql.execute("RENAME TABLE CONFIGURATION TO unavailable_settings");
            try {
                new TriggerEvaluatorJob().execute(null);
            } finally {
                sql.execute("RENAME TABLE unavailable_settings TO CONFIGURATION");
            }
            settings.verify(SettingsService::readLogWindowSettings, times(1));
            evaluator.verifyNoInteractions();
            scope.verify(() -> ScopeResolver.resolveStartedChannelSet(
                    argThat((Monitor m) -> channel.getId().equals(m.getId()))));
            alerts.verify(AlertEventRepository::listPendingProblemAlertEvents);
            alerts.verify(AlertEventRepository::listPendingResolvedAlertEvents);
        }
        assertEquals(kept.getLastValueJson(), logState(repeat).getLastValueJson());
        assertEquals(kept.getOpenAlertEventId(), logState(repeat).getOpenAlertEventId());
        assertTrue(repeated.size() > repeatChecks);
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(timeoutId).getStatus());
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(eachId).getStatus());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 5})
    void aResumedSweepUsesSpareCapacityForFreshRowsAndStillRevisitsHeldRows(int fresh) {
        Monitor monitor = database.logMonitor("burst", "{\"condition\":\"EACH\",\"outcome\":\"NOTIFICATION\"}");
        List<Long> ids = new ArrayList<>();
        Runnable arrive = () -> ids.add(AlertEventRepository.insertAlertEvent(
                LogNotifications.notification(monitor, "match", "{}", NOW)).getId());
        List<Long> attempted = new ArrayList<>();
        // One slot refills after each dispatch. Leave all rows pending as if held by storm control.
        dispatch.when(ActionDispatcher::notificationRetryCapacity).thenReturn(1);
        dispatch.when(() -> ActionDispatcher.onAlertOpened(any(), any())).thenAnswer(call -> {
            AlertEvent event = call.getArgument(0);
            attempted.add(event.getId());
            return null;
        });
        var retries = new TriggerEvaluatorJob.PendingNotificationRetries();
        LeaseFence fence = LeaseFence.unmanaged();
        for (int i = 0; i < 5; i++) arrive.run();
        retries.retry(fence);
        assertEquals(ids.subList(0, 4), attempted);

        // Finish the first range and use three pages of the next range.
        for (int i = 0; i < 4; i++) arrive.run();
        retries.retry(fence);
        assertEquals(ids.subList(0, 8), attempted);

        // Finishing the resumed range costs one page. Up to three fresh rows fit in this tick.
        for (int i = 0; i < fresh; i++) arrive.run();
        retries.retry(fence);
        assertEquals(ids.subList(0, Math.min(ids.size(), 12)), attempted);

        // A continuous stream must not keep the oldest held rows waiting indefinitely.
        attempted.clear();
        arrive.run();
        retries.retry(fence);
        assertEquals(ids.subList(0, 4), attempted);
    }

    @Test
    void notificationRetriesResumeWhenQueueSpaceRunsOutAndVisitNewArrivalsBeforeWrapping() {
        Monitor monitor = database.logMonitor("notification backlog", "{}");
        List<Long> backlog = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            backlog.add(AlertEventRepository.insertAlertEvent(
                    LogNotifications.notification(monitor, "held", "{}", NOW)).getId());
        }
        List<Long> attempted = new ArrayList<>();
        AtomicInteger capacity = new AtomicInteger(2);
        dispatch.when(ActionDispatcher::notificationRetryCapacity).thenAnswer(call -> capacity.get());
        dispatch.when(() -> ActionDispatcher.onAlertOpened(any(), any())).thenAnswer(call -> {
            AlertEvent event = call.getArgument(0);
            attempted.add(event.getId());
            if (attempted.size() == 1) {
                capacity.set(0);
            }
            return null;
        });
        var retries = new TriggerEvaluatorJob.PendingNotificationRetries();
        LeaseFence fence = LeaseFence.unmanaged();
        retries.retry(fence);
        assertEquals(List.of(backlog.get(0)), attempted);

        List<Long> newer = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            newer.add(AlertEventRepository.insertAlertEvent(
                    LogNotifications.notification(monitor, "fresh", "{}", NOW.plusSeconds(1))).getId());
        }
        capacity.set(2);
        retries.retry(new LeaseFence(fence.leaseName(), fence.nodeId(), fence.epoch()));
        assertEquals(List.of(backlog.get(0), backlog.get(1), backlog.get(2), newer.get(0), newer.get(1)), attempted);

        // Held rows are still pending and can start a new sweep on the next tick.
        retries.retry(fence);
        assertEquals(List.of(backlog.get(0), backlog.get(1), backlog.get(2), newer.get(0), newer.get(1),
                backlog.get(0), backlog.get(1), backlog.get(2), newer.get(0), newer.get(1)), attempted);
    }

    @Test
    void aTimeoutProblemAlsoClearsWithoutDataOnceTheTimeIsUp() {
        Monitor monitor = database.logMonitor("Log errors", "{\"clearMode\":\"TIMEOUT\",\"clearAfterSeconds\":600}");
        evaluate(monitor, NOW, breach(NOW));
        long id = logState(monitor).getOpenAlertEventId();
        evaluate(monitor, NOW.plusSeconds(599), noData());
        assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(id).getStatus());
        evaluate(monitor, NOW.plusSeconds(600), noData());
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(id).getStatus());
        assertNull(logState(monitor).getOpenAlertEventId());
        assertEquals(1, resolved.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"AT_LEAST", "AT_MOST"})
    void aNotificationOutcomeFiresOncePerTransitionIntoBreach(String condition) throws Exception {
        Monitor monitor = database.logMonitor("Log errors",
                "{\"condition\":\"" + condition + "\",\"outcome\":\"NOTIFICATION\"}");
        evaluate(monitor, NOW, breach(NOW));
        evaluate(monitor, NOW.plusSeconds(60), breach(NOW.plusSeconds(60)));
        assertEquals(1, events(monitor, AlertKind.NOTIFICATION).size(), "none while the breach continues");

        evaluate(monitor, NOW.plusSeconds(120), noData());
        evaluate(monitor, NOW.plusSeconds(180), breach(NOW.plusSeconds(180)));
        assertEquals(1, events(monitor, AlertKind.NOTIFICATION).size(), "a data gap does not re-arm it");

        evaluate(monitor, NOW.plusSeconds(240), ok());
        evaluate(monitor, NOW.plusSeconds(300), breach(NOW.plusSeconds(300)));
        List<AlertEvent> notifications = events(monitor, AlertKind.NOTIFICATION);
        assertEquals(2, notifications.size(), "an OK re-arms it");
        assertEquals(List.of(), events(monitor, AlertKind.PROBLEM));

        AlertEvent first = notifications.get(1);
        assertEquals(AlertStatus.RESOLVED, first.getStatus());
        assertTrue(first.isProblemPending());
        assertFalse(first.isResolutionPending());
        assertEquals(NOW, first.getOpenedTime());
        assertEquals("1 matching log line in the last 300s", first.getMessage());
        assertEquals(NOW.toString(), details(first).path("lastBreach").asText());
        assertEquals(List.of("NOTIFICATION", "NOTIFICATION"), opened.stream().map(AlertPayload::getEventType).toList());
        assertNull(logState(monitor).getOpenAlertEventId(), "a notification is never held open");
        assertTrue(repeated.isEmpty() && resolved.isEmpty());
    }

    @Test
    void aNotificationOutcomeWaitsForMinConsecutiveBreaches() {
        Monitor monitor = database.logMonitor("Log errors", "{\"outcome\":\"NOTIFICATION\"}");
        monitor.setMinConsecutiveBreaches(2);
        evaluate(monitor, NOW, breach(NOW));
        evaluate(monitor, NOW.plusSeconds(60), ok());
        evaluate(monitor, NOW.plusSeconds(120), breach(NOW.plusSeconds(120)));
        assertEquals(List.of(), events(monitor, AlertKind.NOTIFICATION), "an OK in between restarts the count");
        evaluate(monitor, NOW.plusSeconds(180), breach(NOW.plusSeconds(180)));
        assertEquals(1, events(monitor, AlertKind.NOTIFICATION).size());
    }

    /**
     * The review's case: an error notification that fired, edited into a
     * missing-heartbeat notification. The save re-arms it, so the new
     * condition notifies on its first breach, once.
     */
    @Test
    void savingANotificationMonitorReArmsItSoTheNewConditionNotifiesOnItsFirstBreach() {
        Monitor monitor = database.logMonitor("Errors", "{\"outcome\":\"NOTIFICATION\"}");
        evaluate(monitor, NOW, breach(NOW));
        assertEquals(1, events(monitor, AlertKind.NOTIFICATION).size());

        monitor.setUpdatedTime(NOW.plusSeconds(30));
        configure(monitor, "{\"condition\":\"AT_MOST\",\"threshold\":0,\"outcome\":\"NOTIFICATION\"}");
        for (int minute = 1; minute <= 4; minute++) {
            evaluate(monitor, NOW.plusSeconds(60L * minute), breach(NOW.plusSeconds(60L * minute)));
        }
        assertEquals(2, events(monitor, AlertKind.NOTIFICATION).size(),
                "the edited monitor notifies on its first breach and then stays fired");
    }

    /**
     * MySQL's DATETIME rounds a save at 12:00:00.6 up to 12:00:01, later than
     * an evaluation right after the save. Comparing the evaluated save for
     * equality re-arms once, not again on the next evaluation.
     */
    @Test
    void aSaveTimeTheDatabaseRoundedUpReArmsTheNotificationOnlyOnce() {
        Monitor monitor = database.logMonitor("Errors", "{\"outcome\":\"NOTIFICATION\"}");
        monitor.setUpdatedTime(NOW.plusSeconds(1));
        evaluate(monitor, NOW.plusMillis(800), judged(monitor, NOW.plusMillis(800)));
        evaluate(monitor, NOW.plusMillis(30_800), judged(monitor, NOW.plusMillis(30_800)));
        assertEquals(1, events(monitor, AlertKind.NOTIFICATION).size(), "the same save, so no second notification");

        monitor.setUpdatedTime(NOW.plusSeconds(40));
        evaluate(monitor, NOW.plusSeconds(60), judged(monitor, NOW.plusSeconds(60)));
        assertEquals(2, events(monitor, AlertKind.NOTIFICATION).size(), "a new save re-arms it");
    }

    /**
     * With a collector interval longer than the evaluator's, an evaluation
     * can find no new counts. It judges nothing, so it is not another breach,
     * and it doesn't move the open problem's last breach; the problem still
     * gets its still-open pass.
     */
    @Test
    void anEvaluationWithNothingNewNeitherCountsNorRefreshesTheLastBreach() throws Exception {
        Monitor monitor = database.logMonitor("Errors", "{}");
        monitor.setMinConsecutiveBreaches(2);
        evaluate(monitor, NOW.plusSeconds(1), breach(NOW.plusSeconds(1)));
        evaluate(monitor, NOW.plusSeconds(31), nothingNew());
        assertEquals(List.of(), events(monitor, AlertKind.PROBLEM), "one judged breach");

        evaluate(monitor, NOW.plusSeconds(61), breach(NOW.plusSeconds(61)));
        List<AlertEvent> opened = events(monitor, AlertKind.PROBLEM);
        assertEquals(1, opened.size(), "the second judged breach");
        int passes = repeated.size();
        evaluate(monitor, NOW.plusSeconds(91), nothingNew());
        assertEquals(NOW.plusSeconds(61).toString(), details(opened.get(0)).path("lastBreach").asText(),
                "nothing new doesn't refresh it");
        assertEquals(passes + 1, repeated.size(), "repeats and escalation still get their pass");
    }

    /** A timed problem still clears while nothing new is counted, from its last breach. */
    @Test
    void aTimedProblemClearsWhileNothingNewIsCounted() throws Exception {
        Monitor monitor = database.logMonitor("Log errors", "{\"clearMode\":\"TIMEOUT\",\"clearAfterSeconds\":120}");
        evaluate(monitor, NOW.plusSeconds(1), breach(NOW.plusSeconds(1)));
        long id = logState(monitor).getOpenAlertEventId();
        evaluate(monitor, NOW.plusSeconds(61), EvaluationOutcome.ok("{\"count\":0,\"verdict\":\"OK\"}"));
        evaluate(monitor, NOW.plusSeconds(91), nothingNew());
        assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(id).getStatus(), "held open by its timeout");
        evaluate(monitor, NOW.plusSeconds(121), nothingNew());
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(id).getStatus(),
                "120 seconds after the breach, though nothing new was counted");
        assertEquals(TriggerStatus.OK, logState(monitor).getState(), "the last judged verdict was OK");
    }

    /**
     * The review's case: a problem left open when the monitor's outcome
     * became notifications got no repeats, escalation or timeout while
     * nothing new was counted.
     */
    @Test
    void aProblemLeftOnANotificationMonitorGetsItsStillOpenPassWhileNothingIsNew() {
        Monitor monitor = database.logMonitor("Errors", "{}");
        evaluate(monitor, NOW.plusSeconds(1), breach(NOW.plusSeconds(1)));
        assertEquals(1, events(monitor, AlertKind.PROBLEM).size());
        configure(monitor, "{\"outcome\":\"NOTIFICATION\"}");
        int passes = repeated.size();
        evaluate(monitor, NOW.plusSeconds(31), nothingNew());
        assertEquals(passes + 1, repeated.size(), "repeats and escalation still get their pass");
    }

    /** The review's case: an evaluation that threw skipped the open problem's still-open pass. */
    @Test
    void anOpenProblemGetsItsStillOpenPassWhenTheEvaluationThrows() {
        Monitor monitor = database.logMonitor("Errors", "{}");
        evaluate(monitor, NOW.plusSeconds(1), breach(NOW.plusSeconds(1)));
        int passes = repeated.size();
        try (MockedStatic<LogEventsEvaluator> evaluator = mockStatic(LogEventsEvaluator.class)) {
            evaluator.when(() -> LogEventsEvaluator.evaluate(any(), any(), any(), any()))
                    .thenThrow(new IllegalStateException("unreadable rows"));
            assertThrows(IllegalStateException.class, () -> TriggerEvaluatorJob.evaluateMonitor(monitor, NOW.plusSeconds(31)));
        }
        assertEquals(passes + 1, repeated.size(), "repeats and escalation still get their pass");
    }

    /**
     * The review's case: when the still-open pass failed too, its failure
     * replaced the evaluation's, so the evaluation's failure was never logged.
     * The evaluation's is thrown, carrying the pass's as suppressed, and both
     * are logged: the pass's here, the evaluation's by the tick.
     */
    @Test
    void whenTheStillOpenPassFailsTooBothFailuresAreKeptAndLogged() {
        Monitor monitor = database.logMonitor("Errors", "{}");
        evaluate(monitor, NOW.plusSeconds(1), breach(NOW.plusSeconds(1)));
        IllegalStateException evaluation = new IllegalStateException("unreadable rows");
        IllegalStateException pass = new IllegalStateException("the pass failed too");
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream original = System.err;
        try (MockedStatic<LogEventsEvaluator> evaluator = mockStatic(LogEventsEvaluator.class);
                MockedStatic<TriggerEvaluatorJob> job = mockStatic(TriggerEvaluatorJob.class, CALLS_REAL_METHODS)) {
            evaluator.when(() -> LogEventsEvaluator.evaluate(any(), any(), any(), any())).thenThrow(evaluation);
            job.when(() -> TriggerEvaluatorJob.stillOpen(any(), any(), any(), any())).thenThrow(pass);
            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                    () -> TriggerEvaluatorJob.evaluateMonitor(monitor, NOW.plusSeconds(31)));
            assertSame(evaluation, thrown);
            assertEquals(List.of(pass), List.of(thrown.getSuppressed()));

            System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
            new TriggerEvaluatorJob().execute(null);
        } finally {
            System.setErr(original);
        }
        String logged = captured.toString(StandardCharsets.UTF_8);
        assertTrue(logged.contains("The open problem of monitor " + monitor.getId() + " (Errors) got no repeat"), logged);
        assertTrue(logged.contains("Evaluation failed for monitor " + monitor.getId() + " (Errors)"), logged);
        assertTrue(logged.contains("unreadable rows"), logged);
        assertTrue(logged.contains("Suppressed: java.lang.IllegalStateException: the pass failed too"), logged);
    }

    /**
     * The review's case: an Error in one monitor's evaluation, such as running
     * out of a resource, ended the whole tick. Only a VirtualMachineError still
     * does; anything else costs only that monitor.
     */
    @Test
    void oneMonitorsErrorDoesNotEndTheTickForTheOthers() {
        Monitor broken = database.logMonitor("Broken", "{}");
        Monitor fine = database.logMonitor("Fine", "{}");
        try (MockedStatic<LogEventsEvaluator> evaluator = mockStatic(LogEventsEvaluator.class)) {
            evaluator.when(() -> LogEventsEvaluator.evaluate(argThat(m -> m != null && broken.getId().equals(m.getId())),
                    any(), any(), any())).thenThrow(new LinkageError("a class failed to load"));
            evaluator.when(() -> LogEventsEvaluator.evaluate(argThat(m -> m != null && fine.getId().equals(m.getId())),
                    any(), any(), any())).thenReturn(breach(NOW));
            evaluator.when(() -> LogEventsEvaluator.judgedNothing(any())).thenCallRealMethod();
            new TriggerEvaluatorJob().execute(null);
        }
        assertEquals(1, events(fine, AlertKind.PROBLEM).size(), "the monitor after the broken one was evaluated");
    }

    /** What the evaluator says when no window has new counts. */
    private static EvaluationOutcome nothingNew() {
        return EvaluationOutcome.insufficientData("{\"windows\":0}");
    }

    /** A breach that says which save it judged, as the real evaluator's does. */
    private static EvaluationOutcome judged(Monitor monitor, Instant at) {
        return EvaluationOutcome.breach("{\"count\":1,\"lastBreach\":\"" + at + "\",\"savedAt\":\""
                + monitor.getUpdatedTime() + "\"}", "1 matching log line in the last 300s");
    }

    @Test
    void savingAProblemMonitorStartsItsConsecutiveBreachesAgain() {
        Monitor monitor = database.logMonitor("Errors", "{}");
        monitor.setMinConsecutiveBreaches(2);
        evaluate(monitor, NOW, breach(NOW));

        monitor.setUpdatedTime(NOW.plusSeconds(30));
        configure(monitor, "{\"threshold\":2}");
        evaluate(monitor, NOW.plusSeconds(60), breach(NOW.plusSeconds(60)));
        assertEquals(List.of(), events(monitor, AlertKind.PROBLEM), "the breach before the save doesn't count");
        evaluate(monitor, NOW.plusSeconds(120), breach(NOW.plusSeconds(120)));
        assertEquals(1, events(monitor, AlertKind.PROBLEM).size());
    }

    @Test
    void switchingTheOutcomeToNotificationsResolvesTheOpenProblemAndStartsFresh() {
        Monitor monitor = database.logMonitor("Log errors", "{}");
        evaluate(monitor, NOW, breach(NOW));
        long problem = logState(monitor).getOpenAlertEventId();

        configure(monitor, "{\"outcome\":\"NOTIFICATION\"}");
        evaluate(monitor, NOW.plusSeconds(60), ok());
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(problem).getStatus());
        assertNull(logState(monitor).getOpenAlertEventId());
        assertEquals(List.of(OUTCOME_CHANGED), resolved.stream().map(AlertPayload::getMessage).toList());
        assertEquals("Log", resolved.get(0).getChannelName());

        evaluate(monitor, NOW.plusSeconds(120), breach(NOW.plusSeconds(120)));
        assertEquals(1, events(monitor, AlertKind.NOTIFICATION).size());
        assertEquals(List.of(AlertStatus.RESOLVED),
                events(monitor, AlertKind.PROBLEM).stream().map(AlertEvent::getStatus).toList(), "nothing else is open");
        assertNull(logState(monitor).getOpenAlertEventId());
        assertEquals(List.of("PROBLEM", "NOTIFICATION"), opened.stream().map(AlertPayload::getEventType).toList());
        assertEquals(1, resolved.size());
    }

    @Test
    void aBreachAtTheSwitchResolvesTheProblemAndNotifiesOnceOnTheFreshState() {
        Monitor monitor = database.logMonitor("Log errors", "{}");
        evaluate(monitor, NOW, breach(NOW));
        long problem = logState(monitor).getOpenAlertEventId();

        configure(monitor, "{\"outcome\":\"NOTIFICATION\"}");
        evaluate(monitor, NOW.plusSeconds(60), breach(NOW.plusSeconds(60)));
        evaluate(monitor, NOW.plusSeconds(120), breach(NOW.plusSeconds(120)));
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(problem).getStatus());
        assertEquals(List.of(OUTCOME_CHANGED), resolved.stream().map(AlertPayload::getMessage).toList());
        assertEquals(1, events(monitor, AlertKind.NOTIFICATION).size(), "one per transition into breach");
        assertEquals(TriggerStatus.PROBLEM, logState(monitor).getState());
        assertNull(logState(monitor).getOpenAlertEventId());
    }

    @Test
    void switchingToANotificationForEachOccurrenceAlsoResolvesTheOpenProblem() {
        Monitor monitor = database.logMonitor("Log errors", "{}");
        evaluate(monitor, NOW, breach(NOW));
        long problem = logState(monitor).getOpenAlertEventId();

        configure(monitor, "{\"condition\":\"EACH\",\"outcome\":\"NOTIFICATION\"}");
        evaluate(monitor, NOW.plusSeconds(60), breach(NOW.plusSeconds(60)));
        evaluate(monitor, NOW.plusSeconds(120), breach(NOW.plusSeconds(120)));
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(problem).getStatus());
        assertNull(logState(monitor).getOpenAlertEventId());
        assertEquals(List.of(OUTCOME_CHANGED), resolved.stream().map(AlertPayload::getMessage).toList());
        assertEquals(List.of(), events(monitor, AlertKind.NOTIFICATION), "the nodes write these, not the leader");
    }

    /**
     * The review's case: a 60-second collector, a 30-second evaluator and a
     * 30-second window. A line six seconds after a flush is written by the
     * next flush, a minute later, when the window has moved on by 60 seconds.
     * That evaluation reaches back to where the previous window ended, kept
     * in the trigger state, so the line is counted and notifies.
     */
    @Test
    void aLineSixSecondsAfterAFlushIsCountedWhenTheCollectorIntervalIsLongerThanTheWindow() throws Exception {
        database.collectorIntervalSeconds(60);
        database.setting("evaluator.interval.seconds", 30);
        Monitor monitor = database.logMonitor("Every error",
                "{\"windowSeconds\":30,\"threshold\":1,\"outcome\":\"NOTIFICATION\"}");
        samples(monitor, sample("node-a", NOW, 0, null));
        TriggerEvaluatorJob.evaluateMonitor(monitor, NOW.plusSeconds(30));
        assertEquals(List.of(), events(monitor, AlertKind.NOTIFICATION));

        samples(monitor, new MatchSample(null, "node-a", 0, null, NOW.plusSeconds(60), 1, null, true,
                "{\"" + NOW.plusSeconds(6).getEpochSecond() + "\":1}"));
        TriggerEvaluatorJob.evaluateMonitor(monitor, NOW.plusMillis(60_500));
        List<AlertEvent> notified = events(monitor, AlertKind.NOTIFICATION);
        assertEquals(1, notified.size(), "the line six seconds after the first flush notifies");
        assertEquals("1 matching log line in 30s, within the last 89s (at least 1)", notified.get(0).getMessage(),
                "every 30-second window ending in the 60 seconds since the last judged end");
    }

    @Test
    void eachOccurrenceAsANotificationIsLeftToTheNodesAndEachOccurrenceAsAProblemIsEvaluated() {
        Monitor notifications = database.logMonitor("each", "{\"condition\":\"EACH\",\"outcome\":\"NOTIFICATION\"}");
        Monitor problems = database.logMonitor("each problem", "{\"condition\":\"EACH\"}");
        try (MockedStatic<LogEventsEvaluator> evaluator = mockStatic(LogEventsEvaluator.class)) {
            evaluator.when(() -> LogEventsEvaluator.evaluate(any(), any(), any(), any())).thenReturn(breach(NOW));
            TriggerEvaluatorJob.evaluateMonitor(notifications, NOW);
            evaluator.verify(() -> LogEventsEvaluator.evaluate(any(), any(), any(), any()), never());
            TriggerEvaluatorJob.evaluateMonitor(problems, NOW);
        }
        assertEquals(List.of(), TriggerStateRepository.listTriggerStatesByMonitor(notifications.getId()));
        assertEquals(List.of(), events(notifications, AlertKind.NOTIFICATION));
        assertEquals(1, events(problems, AlertKind.PROBLEM).size());
    }

    @Test
    void aChannelRowOnALogMonitorIsClosedAsAKindChangeAndTheLogRowStays() {
        Monitor monitor = database.logMonitor("Log errors", "{\"threshold\":1}");
        AlertEvent channelEvent = openRow(monitor, SubjectType.CHANNEL, CHANNEL);
        AlertEvent logEvent = openRow(monitor, SubjectType.SERVER, null);

        // No rows at all: INSUFFICIENT_DATA, which never clears the Log row.
        TriggerEvaluatorJob.evaluateMonitor(monitor, NOW);

        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(channelEvent.getId()).getStatus());
        assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(logEvent.getId()).getStatus());
        assertEquals(1, resolved.size());
        assertTrue(resolved.get(0).getMessage().startsWith("Monitor kind changed"), resolved.get(0).getMessage());
        assertEquals("name of " + CHANNEL, resolved.get(0).getChannelName());
        assertNull(TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, null).getOpenAlertEventId());
        assertEquals(logEvent.getId(), logState(monitor).getOpenAlertEventId());
    }

    @Test
    void aLogRowOnAChannelMonitorIsClosedAsAKindChange() {
        Monitor channelMonitor = new Monitor();
        channelMonitor.setName("Inactivity");
        channelMonitor.setMonitorType(MonitorType.INACTIVITY);
        channelMonitor.setScopeType(ScopeType.ALL);
        channelMonitor.setSeverity(Severity.WARNING);
        channelMonitor.setConfigJson("{}");
        channelMonitor.setEnabled(true);
        channelMonitor.setMinConsecutiveBreaches(1);
        channelMonitor.setCreatedTime(NOW);
        MonitorRepository.insertMonitor(channelMonitor);
        AlertEvent logEvent = openRow(channelMonitor, SubjectType.SERVER, null);

        TriggerEvaluatorJob.evaluateMonitor(channelMonitor, NOW);

        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(logEvent.getId()).getStatus());
        assertEquals(1, resolved.size());
        assertTrue(resolved.get(0).getMessage().startsWith("Monitor kind changed"), resolved.get(0).getMessage());
        assertEquals("Log", resolved.get(0).getChannelName());
        TriggerState state = logState(channelMonitor);
        assertNotNull(state);
        assertNull(state.getOpenAlertEventId());
    }

    @Test
    void aStoredLogEventIsAllowedWhileAChannelEventWithoutAChannelIdIsUnknown() {
        Monitor monitor = logMonitor(5);
        try (MockedStatic<MonitorRepository> monitors = mockStatic(MonitorRepository.class);
                MockedStatic<MaintenanceWindowRepository> windows = mockStatic(MaintenanceWindowRepository.class)) {
            monitors.when(() -> MonitorRepository.getMonitor(5)).thenReturn(monitor);
            AlertEvent logEvent = new AlertEvent();
            logEvent.setId(99L);
            logEvent.setMonitorId(5);
            logEvent.setSubjectType(SubjectType.SERVER);
            assertEquals(NotificationSuppression.Decision.ALLOW, NotificationSuppression.decision(logEvent, NOW));
            assertFalse(NotificationSuppression.isSuppressed(logEvent, NOW));
            assertFalse(NotificationSuppression.isSuppressed(monitor, ProblemSubject.server(), NOW));

            AlertEvent damaged = new AlertEvent();
            damaged.setMonitorId(5);
            assertEquals(NotificationSuppression.Decision.UNKNOWN, NotificationSuppression.decision(damaged, NOW));
            assertTrue(NotificationSuppression.isSuppressed(monitor, (String) null, NOW));
        }
    }

    @Test
    void onlyAnAllScopeWindowOrScheduleAppliesToALogSubject() {
        Monitor monitor = logMonitor(5);
        List<MaintenanceWindow> narrow = new ArrayList<>();
        for (ScopeType scopeType : List.of(ScopeType.CHANNEL, ScopeType.GROUP, ScopeType.TAG)) {
            narrow.add(window(WindowMode.SUPPRESS, scopeType, NOW.minusSeconds(60), NOW.plusSeconds(60)));
            narrow.add(window(WindowMode.ACTIVE, scopeType, NOW.plusSeconds(600), NOW.plusSeconds(1200)));
        }
        try (MockedStatic<MaintenanceWindowRepository> windows = mockStatic(MaintenanceWindowRepository.class)) {
            windows.when(MaintenanceWindowRepository::listEnabledMaintenanceWindows).thenReturn(narrow);
            assertFalse(NotificationSuppression.isSuppressed(monitor, ProblemSubject.server(), NOW));
            scope.verify(() -> ScopeResolver.strictGroupChannelIds(anyString()), never());
            scope.verify(() -> ScopeResolver.strictTagChannelIds(anyString()), never());
            for (MaintenanceWindow each : narrow) {
                windows.when(MaintenanceWindowRepository::listEnabledMaintenanceWindows).thenReturn(List.of(each));
                assertTrue(NotificationSuppression.isSuppressed(monitor, ProblemSubject.channel("c-1"), NOW),
                        "control: the window holds channel c-1 (" + each.getMode() + " " + each.getScopeType() + ")");
            }

            windows.when(MaintenanceWindowRepository::listEnabledMaintenanceWindows).thenReturn(
                    List.of(window(WindowMode.SUPPRESS, ScopeType.ALL, NOW.minusSeconds(60), NOW.plusSeconds(60))));
            assertTrue(NotificationSuppression.isSuppressed(monitor, ProblemSubject.server(), NOW));
            assertFalse(NotificationSuppression.isSuppressed(monitor, ProblemSubject.server(), NOW.plusSeconds(120)),
                    "a window that has ended no longer suppresses");
            windows.when(MaintenanceWindowRepository::listEnabledMaintenanceWindows).thenReturn(
                    List.of(window(WindowMode.ACTIVE, ScopeType.ALL, NOW.minusSeconds(60), NOW.plusSeconds(60))));
            assertFalse(NotificationSuppression.isSuppressed(monitor, ProblemSubject.server(), NOW));
            assertTrue(NotificationSuppression.isSuppressed(monitor, ProblemSubject.server(), NOW.plusSeconds(120)),
                    "outside an ALL-scope alerting schedule a Log problem is held too");
        }
    }

    @Test
    void aDependencyMatchesOnlyTheParentsOpenProblemOnTheSameSubjectKind() {
        Monitor child = logMonitor(3);
        child.setSuppressedByMonitorId(2);
        Monitor channelChild = logMonitor(4);
        channelChild.setMonitorType(MonitorType.INACTIVITY);
        channelChild.setSuppressedByMonitorId(2);
        AlertEvent open = new AlertEvent();
        open.setId(88L);
        open.setStatus(AlertStatus.PROBLEM);
        try (MockedStatic<MonitorRepository> monitors = mockStatic(MonitorRepository.class);
                MockedStatic<TriggerStateRepository> states = mockStatic(TriggerStateRepository.class);
                MockedStatic<AlertEventRepository> alerts = mockStatic(AlertEventRepository.class);
                MockedStatic<MaintenanceWindowRepository> windows = mockStatic(MaintenanceWindowRepository.class)) {
            monitors.when(() -> MonitorRepository.getMonitor(2)).thenReturn(logMonitor(2));
            alerts.when(() -> AlertEventRepository.getAlertEvent(88L)).thenReturn(open);
            TriggerState parentLog = parentState(SubjectType.SERVER, null);
            states.when(() -> TriggerStateRepository.listTriggerStatesByMonitor(2)).thenReturn(List.of(parentLog));
            assertTrue(NotificationSuppression.isSuppressed(child, ProblemSubject.server(), NOW));
            assertFalse(NotificationSuppression.isSuppressed(channelChild, ProblemSubject.channel("c-1"), NOW));

            // A null-channel CHANNEL row is not the Log subject.
            states.when(() -> TriggerStateRepository.listTriggerStatesByMonitor(2)).thenReturn(
                    List.of(parentState(SubjectType.CHANNEL, "c-1"), parentState(SubjectType.CHANNEL, null)));
            assertFalse(NotificationSuppression.isSuppressed(child, ProblemSubject.server(), NOW));
        }
    }

    private void evaluate(Monitor monitor, Instant at, EvaluationOutcome outcome) {
        try (MockedStatic<LogEventsEvaluator> evaluator = mockStatic(LogEventsEvaluator.class)) {
            evaluator.when(() -> LogEventsEvaluator.evaluate(any(), any(), any(), any())).thenReturn(outcome);
            evaluator.when(() -> LogEventsEvaluator.judgedNothing(any())).thenCallRealMethod();
            TriggerEvaluatorJob.evaluateMonitor(monitor, at);
        }
    }

    /** Saves a new config, as an edit in the UI would; the evaluator reads the monitor it is handed. */
    private static void configure(Monitor monitor, String configJson) {
        monitor.setConfigJson(configJson);
        MonitorRepository.updateMonitor(monitor);
    }

    private static EvaluationOutcome breach(Instant at) {
        return EvaluationOutcome.breach("{\"count\":1,\"lastBreach\":\"" + at + "\"}", "1 matching log line in the last 300s");
    }

    private static EvaluationOutcome ok() {
        return EvaluationOutcome.ok("{\"count\":0}");
    }

    private static EvaluationOutcome noData() {
        return EvaluationOutcome.insufficientData("{\"count\":0}");
    }

    private static TriggerState logState(Monitor monitor) {
        return TriggerStateRepository.getTriggerState(monitor.getId(), SubjectType.SERVER, null, null);
    }

    /** A monitor's alert events of one kind, newest first. */
    private static List<AlertEvent> events(Monitor monitor, AlertKind kind) {
        return AlertEventRepository.listRecentAlertEvents(100, kind).stream()
                .filter(event -> monitor.getId().equals(event.getMonitorId())).toList();
    }

    private static JsonNode details(AlertEvent event) throws Exception {
        return Json.mapper().readTree(AlertEventRepository.getAlertEvent(event.getId()).getDetailsJson());
    }

    /** Writes an open problem and its trigger row directly, the way a database edit would leave them. */
    private static AlertEvent openRow(Monitor monitor, SubjectType type, String channelId) {
        AlertEvent event = new AlertEvent();
        event.setMonitorId(monitor.getId());
        event.setSubjectType(type);
        event.setChannelId(channelId);
        event.setSeverity(Severity.HIGH);
        event.setStatus(AlertStatus.PROBLEM);
        event.setMessage("opened before the kind changed");
        event.setOpenedTime(NOW.minusSeconds(3600));
        AlertEventRepository.insertAlertEvent(event);
        TriggerState state = new TriggerState();
        state.setMonitorId(monitor.getId());
        state.setSubjectType(type);
        state.setChannelId(channelId);
        state.setState(TriggerStatus.PROBLEM);
        state.setConsecutiveBreachCount(1);
        state.setOpenAlertEventId(event.getId());
        state.setLastChangeTime(event.getOpenedTime());
        state.setLastEvaluatedTime(event.getOpenedTime());
        TriggerStateRepository.insertTriggerState(state);
        return event;
    }

    /** A row whose lines were all logged in the second before it was written. */
    private static MatchSample sample(String node, Instant time, long count, String matchesJson) {
        return new MatchSample(null, node, 0, null, time, count, matchesJson, true,
                count > 0 ? "{\"" + (time.getEpochSecond() - 1) + "\":" + count + "}" : null);
    }

    private static void samples(Monitor monitor, MatchSample... samples) {
        List<MatchSample> rows = new ArrayList<>();
        for (MatchSample sample : samples) {
            rows.add(new MatchSample(null, sample.nodeId(), monitor.getId(), null, sample.sampleTime(),
                    sample.matchCount(), sample.samplesJson(), true, sample.secondCounts()));
        }
        MatchSampleRepository.insertSamples(rows);
    }

    private static String matches(String node, Instant time) {
        return "[{\"time\":\"" + time + "\",\"node\":\"" + node + "\",\"level\":\"ERROR\","
                + "\"logger\":\"transformer\",\"message\":\"boom on " + node + "\"}]";
    }

    private static Monitor logMonitor(int id) {
        Monitor monitor = new Monitor();
        monitor.setId(id);
        monitor.setEnabled(true);
        monitor.setMonitorType(MonitorType.LOG_EVENTS);
        monitor.setScopeType(ScopeType.ALL);
        return monitor;
    }

    private static TriggerState parentState(SubjectType type, String channelId) {
        TriggerState state = new TriggerState();
        state.setMonitorId(2);
        state.setSubjectType(type);
        state.setChannelId(channelId);
        state.setState(TriggerStatus.PROBLEM);
        state.setOpenAlertEventId(88L);
        return state;
    }

    private static MaintenanceWindow window(WindowMode mode, ScopeType scopeType, Instant from, Instant until) {
        MaintenanceWindow window = new MaintenanceWindow();
        window.setId(1);
        window.setName("schedule");
        window.setEnabled(true);
        window.setMode(mode);
        window.setScopeType(scopeType);
        window.setScopeId(scopeType == ScopeType.ALL ? null : scopeType == ScopeType.CHANNEL ? "c-1" : "scope");
        window.setRepeatType(WindowRepeat.NONE);
        window.setActiveFrom(from);
        window.setActiveUntil(until);
        return window;
    }
}
