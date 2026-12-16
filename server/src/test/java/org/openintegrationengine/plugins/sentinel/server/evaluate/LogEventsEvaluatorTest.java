/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.evaluate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import com.fasterxml.jackson.databind.JsonNode;

import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;
import org.openintegrationengine.plugins.sentinel.server.db.MatchSampleRepository;
import org.openintegrationengine.plugins.sentinel.server.db.NodeLeaseRepository;
import org.openintegrationengine.plugins.sentinel.server.log.LogMatchTestDatabase;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.server.service.SettingsService;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.TriggerState;

/**
 * Log monitor evaluation against the real Derby schema and mapper. Windows are
 * {@code [NOW - 300s, NOW]} unless a test says otherwise, and the collector
 * interval is the default 30 seconds, so a window is covered when its earliest
 * row is at most 60 seconds after {@code START}.
 */
class LogEventsEvaluatorTest {

    private static final Instant NOW = Instant.parse("2026-11-21T12:00:00Z");
    private static final Instant START = NOW.minusSeconds(300);

    private LogMatchTestDatabase database;

    @BeforeEach
    void setup() throws Exception {
        database = new LogMatchTestDatabase();
    }

    @AfterEach
    void cleanup() throws Exception {
        database.close();
    }

    private static void rows(Monitor monitor, MatchSample... rows) {
        List<MatchSample> samples = new ArrayList<>();
        for (MatchSample row : rows) {
            samples.add(new MatchSample(null, row.nodeId(), monitor.getId(), null, row.sampleTime(), row.matchCount(),
                    row.samplesJson(), row.complete(), row.secondCounts()));
        }
        MatchSampleRepository.insertSamples(samples);
    }

    /** A row whose lines were all logged in the second before it was written. */
    private static MatchSample row(String node, Instant time, long count) {
        return new MatchSample(null, node, 0, null, time, count, null, true, seconds(time, count));
    }

    private static MatchSample incomplete(String node, Instant time, long count) {
        return new MatchSample(null, node, 0, null, time, count, null, false, seconds(time, count));
    }

    private static MatchSample row(String node, Instant time, long count, String matches) {
        return new MatchSample(null, node, 0, null, time, count, matches, true, seconds(time, count));
    }

    /** A row as written before schema v15, without per-second counts. */
    private static MatchSample legacy(String node, Instant time, long count) {
        return new MatchSample(null, node, 0, null, time, count, null, true, null);
    }

    /** A row written at {@code time} whose lines were logged at the given seconds. */
    private static MatchSample late(String node, Instant time, Instant... lines) {
        TreeMap<Long, Long> seconds = new TreeMap<>();
        for (Instant line : lines) {
            seconds.merge(line.getEpochSecond(), 1L, Long::sum);
        }
        StringBuilder json = new StringBuilder("{");
        seconds.forEach((second, count) -> json.append(json.length() > 1 ? "," : "")
                .append('"').append(second).append("\":").append(count));
        return new MatchSample(null, node, 0, null, time, lines.length, null, true, json.append('}').toString());
    }

    /** Lines logged in the second before the row: a row is written after the lines it counts. */
    private static String seconds(Instant time, long count) {
        return count > 0 ? "{\"" + (time.getEpochSecond() - 1) + "\":" + count + "}" : null;
    }

    private static EvaluationOutcome.Result result(Monitor monitor) {
        return LogEventsEvaluator.evaluate(monitor, NOW).getResult();
    }

    private static JsonNode value(EvaluationOutcome outcome) throws Exception {
        return Json.mapper().readTree(outcome.getValueJson());
    }

    /** A stored matches value with one line per given time. */
    private static String matches(String node, Instant... times) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < times.length; i++) {
            if (i > 0) json.append(',');
            json.append("{\"time\":\"").append(times[i]).append("\",\"node\":\"").append(node)
                    .append("\",\"level\":\"ERROR\",\"logger\":\"transformer\",\"message\":\"")
                    .append(node).append(" at ").append(times[i]).append("\"}");
        }
        return json.append(']').toString();
    }

    @Test
    void theSumAcrossNodesAtTheThresholdIsABreachAndTheValueSaysHowItWasJudged() throws Exception {
        Monitor monitor = database.logMonitor("errors", "{\"threshold\": 3}");
        rows(monitor, row("node-a", START.plusSeconds(10), 1), row("node-b", START.plusSeconds(20), 1),
                row("node-a", NOW.minusSeconds(10), 1), row("node-b", NOW, 0));

        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, NOW);
        assertEquals(EvaluationOutcome.Result.BREACH, outcome.getResult());
        assertEquals("3 matching log lines in the last 300s (at least 3)", outcome.getMessage());
        JsonNode value = value(outcome);
        List<String> keys = new ArrayList<>();
        value.fieldNames().forEachRemaining(keys::add);
        assertEquals(List.of("condition", "count", "threshold", "windowSeconds", "windowStart", "windowEnd",
                "judgedThrough", "windows", "spanStart", "spanCount", "perNode", "lastBreach", "verdict", "countRowsThrough"), keys,
                "matches appear only when the monitor includes them");
        assertEquals(1, value.get("windows").asLong(), "without a previous evaluation, the newest window alone");
        assertEquals(NOW.minusSeconds(310).toString(), value.get("windowStart").asText(), "300 seconds before the end");
        assertEquals(NOW.minusSeconds(10).toString(), value.get("windowEnd").asText(),
                "the oldest of the nodes' newest rows");
        assertEquals("AT_LEAST", value.get("condition").asText());
        assertEquals(3, value.get("count").asLong());
        assertEquals(3, value.get("threshold").asInt());
        assertEquals(300, value.get("windowSeconds").asInt());
        assertEquals(2, value.get("perNode").get("node-a").asLong());
        assertEquals(1, value.get("perNode").get("node-b").asLong());
        assertEquals(NOW.toString(), value.get("lastBreach").asText());
    }

    @Test
    void atLeastBreachesOnACountFromIncompleteRowsHoweverLittleOfTheWindowTheyCover() {
        Monitor monitor = database.logMonitor("errors", "{\"threshold\": 2}");
        rows(monitor, incomplete("node-a", NOW.minusSeconds(5), 2));
        assertEquals(EvaluationOutcome.Result.BREACH, result(monitor));
    }

    @Test
    void atLeastBelowTheThresholdIsOkOnlyWhenTheWindowIsCoveredAndComplete() throws Exception {
        Monitor covered = database.logMonitor("covered", "{\"threshold\": 5}");
        rows(covered, every("node-a", START.minusSeconds(60), NOW.minusSeconds(60), 60));
        rows(covered, row("node-a", START.plusSeconds(90), 1), row("node-a", NOW, 3));
        EvaluationOutcome ok = LogEventsEvaluator.evaluate(covered, NOW);
        assertEquals(EvaluationOutcome.Result.OK, ok.getResult(), "a row at the start, then every two intervals");
        assertNull(ok.getMessage());
        assertEquals(4, value(ok).get("count").asLong());
        assertFalse(value(ok).has("lastBreach"));

        Monitor late = database.logMonitor("late", "{\"threshold\": 5}");
        rows(late, every("node-a", START.plusSeconds(1), NOW, 30));
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, result(late),
                "no row at or before the start, so 'nothing matched' cannot be asserted");

        Monitor gap = database.logMonitor("gap", "{\"threshold\": 5}");
        rows(gap, every("node-a", START.minusSeconds(30), NOW, 30));
        rows(gap, incomplete("node-a", NOW.minusSeconds(15), 1));
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, result(gap), "one incomplete row in a covered window");
    }

    @Test
    void atMostIsOkOnceTheCountExceedsTheThresholdAndBreachesOnlyOnACompleteWindow() throws Exception {
        String config = "{\"condition\": \"AT_MOST\", \"threshold\": 2}";
        Monitor exceeded = database.logMonitor("exceeded", config);
        rows(exceeded, incomplete("node-a", NOW.minusSeconds(5), 3));
        EvaluationOutcome ok = LogEventsEvaluator.evaluate(exceeded, NOW);
        assertEquals(EvaluationOutcome.Result.OK, ok.getResult(), "a count over the bound is evidence whatever the rows");
        assertFalse(value(ok).has("lastBreach"));

        Monitor quiet = database.logMonitor("quiet", config);
        rows(quiet, every("node-a", START.minusSeconds(30), NOW.minusSeconds(30), 30));
        rows(quiet, row("node-a", START.plusSeconds(10), 1), row("node-a", NOW, 1));
        EvaluationOutcome breach = LogEventsEvaluator.evaluate(quiet, NOW);
        assertEquals(EvaluationOutcome.Result.BREACH, breach.getResult());
        assertEquals("2 matching log lines in the last 300s (at most 2)", breach.getMessage());
        assertEquals("AT_MOST", value(breach).get("condition").asText());
        assertEquals(NOW.toString(), value(breach).get("lastBreach").asText());

        Monitor gap = database.logMonitor("gap", config);
        rows(gap, every("node-a", START.minusSeconds(30), NOW.minusSeconds(30), 30));
        rows(gap, row("node-a", START.plusSeconds(10), 1), incomplete("node-a", NOW, 1));
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, result(gap));
        Monitor unwatched = database.logMonitor("unwatched", config);
        rows(unwatched, row("node-a", NOW.minusSeconds(10), 0));
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, result(unwatched));
    }

    @Test
    void aLiveCollectorWithOnlyPreSaveRowsLeavesTheWindowIncomplete() {
        Monitor monitor = database.logMonitor("heartbeat", "{\"condition\":\"AT_MOST\",\"threshold\":0}");
        Instant saved = START.minusSeconds(30);
        monitor.setUpdatedTime(saved);
        rows(monitor, every("node-a", saved, NOW, 30));
        rows(monitor, row("node-b", saved.minusSeconds(1), 0));
        assertTrue(NodeLeaseRepository.refreshNodePresence("sentinel-presence-node-a", "node-a", 90, Map.of(),
                () -> true));
        assertEquals(EvaluationOutcome.Result.BREACH, result(monitor));

        assertTrue(NodeLeaseRepository.refreshNodePresence("sentinel-presence-node-b", "node-b", 90, Map.of(),
                () -> true));
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, result(monitor));
    }

    @ParameterizedTest
    @CsvSource({"AT_LEAST, OK, BREACH", "AT_MOST, BREACH, OK"})
    void anUnreadablePresenceRegistryLeavesOnlyTheVerifiedCountsAsEvidence(String condition,
            EvaluationOutcome.Result quiet, EvaluationOutcome.Result exceeded) throws Exception {
        Monitor monitor = database.logMonitor("heartbeat", "{\"condition\":\"" + condition + "\",\"threshold\":1}");
        rows(monitor, every("node-a", START, NOW, 30));
        assertEquals(quiet, result(monitor));

        try (var connection = database.connection(); var sql = connection.createStatement()) {
            sql.executeUpdate("RENAME TABLE sentinel_node_lease TO unavailable_node_lease");
        }
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, result(monitor));
        rows(monitor, row("node-a", NOW.minusSeconds(1), 2));
        assertEquals(exceeded, result(monitor));
    }

    @Test
    void aBackloggedRowOutsideTheNormalReadCanProveAPreviouslyJudgedWindow() throws Exception {
        Monitor monitor = database.logMonitor("errors", "{\"threshold\":2}");
        for (String node : List.of("node-a", "node-b")) {
            assertTrue(NodeLeaseRepository.refreshNodePresence("sentinel-presence-" + node, node, 90, Map.of(),
                    () -> true));
        }
        Instant old = NOW.minusSeconds(600);
        rows(monitor, row("node-a", old, 1), row("node-a", NOW.minusSeconds(500), 0), row("node-a", NOW, 0));
        TriggerState prior = new TriggerState();
        prior.setLastValueJson(LogEventsEvaluator.evaluate(monitor, NOW.minusSeconds(500)).getValueJson());
        prior.setLastValueJson(LogEventsEvaluator.evaluate(monitor, NOW, SettingsService.get(), prior).getValueJson());

        // The backlog kept the row's sample time 500 seconds behind the clock. The normal range starts
        // about 420 seconds back, so the read for the missing writer must find the newly written row.
        Instant now = NOW.plusSeconds(1);
        rows(monitor, new MatchSample(null, "node-b", 0, null, NOW.minusSeconds(500), 1, null, true,
                "{\"" + old.minusSeconds(1).getEpochSecond() + "\":1,\"written\":" + now.toEpochMilli() + "}"));
        EvaluationOutcome replay = LogEventsEvaluator.evaluate(monitor, now, SettingsService.get(), prior);
        assertEquals(EvaluationOutcome.Result.BREACH, replay.getResult(), replay.getValueJson());
        JsonNode details = value(replay);
        assertEquals(2, details.path("count").asInt());
        assertEquals(1, details.path("perNode").path("node-a").asInt());
        assertEquals(1, details.path("perNode").path("node-b").asInt());
        assertEquals(NOW.toString(), details.path("judgedThrough").asText());
        assertEquals(0, details.path("spanCount").asInt());
        assertTrue(details.path("lateBreach").asBoolean());
        assertFalse(LogEventsEvaluator.judgedNothing(replay));

        prior.setLastValueJson(replay.getValueJson());
        assertTrue(LogEventsEvaluator.judgedNothing(LogEventsEvaluator.evaluate(monitor, now.plusSeconds(1),
                SettingsService.get(), prior)), "the saved row positions survive a retry with the same window end");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aCaughtUpWriterCannotHideAnEarlierBackloggedCount(boolean previouslySeen) throws Exception {
        Monitor monitor = database.logMonitor("errors", "{\"threshold\":2}");
        for (String node : List.of("node-a", "node-b")) {
            assertTrue(NodeLeaseRepository.refreshNodePresence("sentinel-presence-" + node, node, 90, Map.of(),
                    () -> true));
        }
        Instant old = NOW.minusSeconds(600);
        rows(monitor, row("node-a", old, 1), row("node-a", NOW.minusSeconds(500), 0), row("node-a", NOW, 0));
        if (previouslySeen) {
            rows(monitor, row("node-b", NOW.minusSeconds(530), 0));
        }
        TriggerState prior = new TriggerState();
        prior.setLastValueJson(LogEventsEvaluator.evaluate(monitor, NOW.minusSeconds(500)).getValueJson());
        prior.setLastValueJson(LogEventsEvaluator.evaluate(monitor, NOW, SettingsService.get(), prior).getValueJson());

        Instant now = NOW.plusSeconds(1);
        MatchSample stalled = new MatchSample(null, "node-b", 0, null, NOW.minusSeconds(500), 1, null, true,
                "{\"" + old.minusSeconds(1).getEpochSecond() + "\":1,\"written\":" + NOW.toEpochMilli() + "}");
        // The positive row at the inclusive read boundary must be counted once even if both reads return it.
        rows(monitor, stalled, row("node-b", NOW.minusSeconds(421), 1), row("node-b", NOW, 0));
        EvaluationOutcome replay = LogEventsEvaluator.evaluate(monitor, now, SettingsService.get(), prior);
        assertEquals(EvaluationOutcome.Result.BREACH, replay.getResult(), replay.getValueJson());
        JsonNode details = value(replay);
        assertEquals(3, details.path("count").asInt());
        assertEquals(1, details.path("perNode").path("node-a").asInt());
        assertEquals(2, details.path("perNode").path("node-b").asInt());
        assertTrue(details.path("lateBreach").asBoolean());
        assertEquals(0, details.path("windows").asInt());
        assertEquals(0, details.path("spanCount").asInt());

        prior.setLastValueJson(replay.getValueJson());
        assertTrue(LogEventsEvaluator.judgedNothing(LogEventsEvaluator.evaluate(monitor, now.plusSeconds(1),
                SettingsService.get(), prior)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDepartedWriterCanProveABreachWithItsFinalBackloggedRow(boolean previouslyWrote) throws Exception {
        Monitor monitor = database.logMonitor("errors", "{\"threshold\":2}");
        for (String node : List.of("node-a", "node-b")) {
            assertTrue(NodeLeaseRepository.refreshNodePresence("sentinel-presence-" + node, node, 90, Map.of(),
                    () -> true));
        }
        Instant old = NOW.minusSeconds(600);
        rows(monitor, row("node-a", old, 1), row("node-a", NOW.minusSeconds(500), 0), row("node-a", NOW, 0));
        if (previouslyWrote) {
            rows(monitor, row("node-b", NOW.minusSeconds(530), 0));
        }
        TriggerState prior = new TriggerState();
        prior.setLastValueJson(LogEventsEvaluator.evaluate(monitor, NOW.minusSeconds(500)).getValueJson());
        EvaluationOutcome before = LogEventsEvaluator.evaluate(monitor, NOW, SettingsService.get(), prior);
        prior.setLastValueJson(before.getValueJson());
        assertEquals(previouslyWrote, value(before).path("countRowsThrough").path("node-b").path(0).asLong(-1) > 0);
        assertTrue(value(before).path("countRowsThrough").has("node-b"));

        Instant stopped = NOW.plusSeconds(1);
        rows(monitor, new MatchSample(null, "node-b", 0, null, NOW.minusSeconds(500), 1, null, false,
                "{\"" + old.minusSeconds(1).getEpochSecond() + "\":1,\"written\":" + stopped.toEpochMilli() + "}"));
        String lease = "sentinel-presence-node-b";
        assertTrue(NodeLeaseRepository.releaseNodeLease(lease, "node-b", NodeLeaseRepository.getNodeLease(lease).getLeaseEpoch()));
        assertEquals(Set.of("node-a"), NodeLeaseRepository.listActiveSentinelNodeIds());

        EvaluationOutcome replay = LogEventsEvaluator.evaluate(monitor, stopped, SettingsService.get(), prior);
        assertEquals(EvaluationOutcome.Result.BREACH, replay.getResult(), replay.getValueJson());
        JsonNode details = value(replay);
        assertEquals(2, details.path("count").asInt());
        assertEquals(1, details.path("perNode").path("node-a").asInt());
        assertEquals(1, details.path("perNode").path("node-b").asInt());
        assertTrue(details.path("lateBreach").asBoolean());
        assertEquals(0, details.path("spanCount").asInt());

        prior.setLastValueJson(replay.getValueJson());
        assertTrue(LogEventsEvaluator.judgedNothing(LogEventsEvaluator.evaluate(monitor, stopped.plusSeconds(1),
                SettingsService.get(), prior)));
    }

    @Test
    void eachOccurrenceIsAtLeastOneAndItsMessageNamesNoBound() throws Exception {
        Monitor monitor = database.logMonitor("each", "{\"condition\": \"EACH\", \"threshold\": 5}");
        rows(monitor, row("node-a", NOW.minusSeconds(5), 1));
        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, NOW);
        assertEquals(EvaluationOutcome.Result.BREACH, outcome.getResult());
        assertEquals("1 matching log line in the last 300s", outcome.getMessage());
        assertEquals("EACH", value(outcome).get("condition").asText());
        assertEquals(1, value(outcome).get("threshold").asInt());
    }

    @Test
    void noRowsAtAllIsInsufficientDataAndBothWindowBoundsAreInclusive() throws Exception {
        Monitor monitor = database.logMonitor("errors", "{}");
        EvaluationOutcome empty = LogEventsEvaluator.evaluate(monitor, NOW);
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, empty.getResult());
        assertTrue(LogEventsEvaluator.judgedNothing(empty), "no node has covered anything, so nothing is judged");

        rows(monitor, row("node-a", START.minusMillis(1), 7), row("node-a", NOW.plusMillis(1), 7));
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, result(monitor));
        // A row exactly at the start and one exactly at now cover the window.
        rows(monitor, every("node-a", START, NOW, 30));
        EvaluationOutcome ok = LogEventsEvaluator.evaluate(monitor, NOW);
        assertEquals(EvaluationOutcome.Result.OK, ok.getResult());
        assertEquals(0, value(ok).get("count").asLong(), "the lines a millisecond before the start and after now");
    }

    @Test
    void theCoverageAllowanceFollowsTheCollectorIntervalSetting() {
        Monitor monitor = database.logMonitor("errors", "{\"windowSeconds\": 3600}");
        rows(monitor, every("node-a", NOW.minusSeconds(4600), NOW.minusSeconds(600), 1000));
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, result(monitor));
        database.collectorIntervalSeconds(600);
        assertEquals(EvaluationOutcome.Result.OK, result(monitor), "two 600-second intervals allow rows 1000 seconds apart");
    }

    @Test
    void everyNodeThatCoversTheWindowIsListedEvenWithNoMatches() throws Exception {
        Monitor monitor = database.logMonitor("errors", "{}");
        rows(monitor, every("node-a", START.minusSeconds(30), NOW, 30));
        rows(monitor, every("node-b", START.minusSeconds(15), NOW.minusSeconds(15), 30));
        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, NOW);
        assertEquals(EvaluationOutcome.Result.OK, outcome.getResult());
        assertEquals(0, value(outcome).get("perNode").get("node-b").asLong(), "a node with rows and no matches is listed");
    }

    /** The rows are read once, also when the window ends a while before now or reaches far back. */
    @Test
    void anEvaluationReadsTheCountRowsOnce() {
        Monitor monitor = database.logMonitor("errors", "{\"threshold\": 1}");
        rows(monitor, row("node-a", NOW.minusSeconds(3_000), 0), row("node-a", NOW.minusSeconds(30), 0));
        TriggerState prior = new TriggerState();
        prior.setMonitorId(monitor.getId());
        prior.setLastValueJson("{\"windowEnd\":\"" + NOW.minusSeconds(2_000) + "\"}");
        try (MockedStatic<MatchSampleRepository> repository = mockStatic(MatchSampleRepository.class, CALLS_REAL_METHODS)) {
            LogEventsEvaluator.evaluate(monitor, NOW, SettingsService.get(), null);
            LogEventsEvaluator.evaluate(monitor, NOW, SettingsService.get(), prior);
            repository.verify(() -> MatchSampleRepository.listCountRows(anyInt(), any(), any()), times(2));
        }
    }

    /**
     * A trigger state from before windowEnd was kept: the window reaches back
     * that evaluation's window and two allowances before it, and isn't taken
     * as complete, so no second is left out and no missing line is assumed.
     */
    @Test
    void aTriggerStateFromBeforeWindowEndWasKeptReachesBackAndIsNotComplete() throws Exception {
        Monitor monitor = database.logMonitor("heartbeat", "{\"condition\": \"AT_MOST\", \"threshold\": 0}");
        List<MatchSample> covering = new ArrayList<>();
        for (int age = 600; age >= 0; age -= 30) {
            covering.add(row("node-a", NOW.minusSeconds(age), 0));
        }
        rows(monitor, covering.toArray(new MatchSample[0]));
        TriggerState prior = new TriggerState();
        prior.setMonitorId(monitor.getId());
        prior.setLastEvaluatedTime(NOW.minusSeconds(60));
        prior.setLastValueJson("{\"windowSeconds\":300}");
        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, NOW, SettingsService.get(), prior);
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, outcome.getResult(), outcome.getValueJson());
        assertEquals(NOW.minusSeconds(60 + 300 + 120).toString(), value(outcome).get("spanStart").asText(),
                "every window ending after this is judged");
        assertEquals(EvaluationOutcome.Result.BREACH,
                LogEventsEvaluator.evaluate(monitor, NOW, SettingsService.get(), null).getResult(),
                "control: without that state the same rows are a complete, empty window");
    }

    @Test
    void theWindowIsClampedToTheEvaluatorIntervalAndTheSampleRetentionAtRunTime() throws Exception {
        Monitor shortWindow = database.logMonitor("short", "{\"windowSeconds\": 30}");
        rows(shortWindow, row("node-a", NOW.minusSeconds(50), 1));
        EvaluationOutcome widened = LogEventsEvaluator.evaluate(shortWindow, NOW);
        assertEquals("1 matching log line in the last 60s (at least 1)", widened.getMessage(),
                "the default 60-second evaluator interval, so no line falls between evaluations");
        assertEquals(60, value(widened).get("windowSeconds").asInt());

        database.setting("retention.sample.days", 1);
        Monitor longWindow = database.logMonitor("long", "{\"windowSeconds\": 172800}");
        rows(longWindow, row("node-a", NOW.minusSeconds(90_000), 5), row("node-a", NOW.minusSeconds(86_390), 0),
                row("node-a", NOW, 0));
        EvaluationOutcome narrowed = LogEventsEvaluator.evaluate(longWindow, NOW);
        assertEquals(0, value(narrowed).get("count").asLong(), "the row older than a day is outside the window");
        assertEquals(86_400, value(narrowed).get("windowSeconds").asInt());
    }

    /**
     * The maintainer's case: a row whose lines' seconds weren't kept counted
     * its whole total at its own second, so after a long outage "at least N"
     * fired on lines that can't have been in the window. Its lines now count
     * only in a window holding its whole span, from its node's previous row's
     * second through a second after its own time, and a window holding part of
     * that span is incomplete. A window shorter than the span never counts
     * them.
     */
    @Test
    void aRowWithoutPerSecondCountsCountsOnlyInAWindowHoldingItsWholeSpan() throws Exception {
        Monitor monitor = database.logMonitor("errors", "{\"threshold\": 5}");
        // Rows as written before schema v15, or after more seconds than a row keeps. The second row's span
        // starts before the window.
        rows(monitor, legacy("node-a", START.minusSeconds(20), 0), legacy("node-a", START.plusSeconds(10), 3),
                legacy("node-a", START.plusSeconds(40), 2), legacy("node-a", NOW.minusSeconds(10), 0));

        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, NOW);
        assertEquals(2, value(outcome).get("count").asLong(), "only the row whose span is inside the window");
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, outcome.getResult(),
                "under 5, and the other row's span is partly outside the window");

        Monitor wide = database.logMonitor("wide", "{\"threshold\": 5, \"windowSeconds\": 400}");
        rows(wide, legacy("node-a", START.minusSeconds(20), 0), legacy("node-a", START.plusSeconds(10), 3),
                legacy("node-a", START.plusSeconds(40), 2), legacy("node-a", NOW.minusSeconds(10), 0));
        EvaluationOutcome both = LogEventsEvaluator.evaluate(wide, NOW);
        assertEquals(5, value(both).get("count").asLong(), "a 400-second window holds both spans");
        assertEquals(EvaluationOutcome.Result.BREACH, both.getResult());

        Monitor quiet = database.logMonitor("quiet", "{\"threshold\": 6}");
        rows(quiet, legacy("node-a", START.minusSeconds(20), 0), legacy("node-a", START.plusSeconds(10), 3),
                legacy("node-a", NOW.minusSeconds(10), 0));
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, LogEventsEvaluator.evaluate(quiet, NOW).getResult(),
                "under 6, but a window that could hold its lines can't say so");
    }

    /**
     * The review's case: the matched lines listed those of a row without
     * per-second counts whose span the deciding window doesn't hold, lines
     * the window doesn't count. A row's lines are listed only when the window
     * counts them.
     */
    @Test
    void theMatchesListOnlyRowsTheDecidingWindowCounts() throws Exception {
        Instant counted = START.plusSeconds(100);
        MatchSample withoutSeconds = new MatchSample(null, "node-a", 0, null, START.plusSeconds(10), 3,
                matches("node-a", START.plusSeconds(5), START.plusSeconds(6), START.plusSeconds(7)), true, null);
        MatchSample bySecond = row("node-a", counted, 2,
                matches("node-a", counted.minusMillis(600), counted.minusMillis(300)));
        for (long window : new long[] {300, 400}) {
            Monitor monitor = database.logMonitor("errors in " + window + " s",
                    "{\"threshold\": 2, \"windowSeconds\": " + window + ", \"includeMatches\": true}");
            rows(monitor, legacy("node-a", START.minusSeconds(20), 0), withoutSeconds, bySecond,
                    legacy("node-a", NOW.minusSeconds(10), 0));
            JsonNode value = value(LogEventsEvaluator.evaluate(monitor, NOW));
            List<String> times = new ArrayList<>();
            value.get("matches").forEach(line -> times.add(line.get("time").asText()));
            // 300 seconds miss the start of the first row's span; 400 hold all of it.
            long expected = window == 300 ? 2 : 5;
            assertEquals(expected, value.get("count").asLong(), window + " s");
            assertEquals(expected, times.size(), window + " s: one listed line for each counted line: " + times);
        }
    }

    @Test
    void aLateRowCountsOnlyTheLinesWhoseSecondIsInsideTheWindow() throws Exception {
        Monitor monitor = database.logMonitor("errors", "{\"threshold\": 3, \"includeMatches\": true}");
        MatchSample late = late("node-a", NOW.minusSeconds(5), START.minusSeconds(100), START.minusSeconds(1), START,
                NOW.minusSeconds(10));
        // A row at now, so the window ends at now and starts at START.
        rows(monitor, row("node-a", START.minusSeconds(30), 0), new MatchSample(null, "node-a", 0, null,
                late.sampleTime(), late.matchCount(), matches("node-a", START.minusSeconds(100), START.minusSeconds(1),
                        START, NOW.minusSeconds(10)), true, late.secondCounts()), row("node-a", NOW, 0));

        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, NOW);
        JsonNode value = value(outcome);
        assertEquals(2, value.get("count").asLong(), "the window's first second counts, the one before it does not");
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, outcome.getResult(), "2 is under 3 and the window "
                + "has no row near its start");
        List<String> times = new ArrayList<>();
        value.get("matches").forEach(line -> times.add(line.get("time").asText()));
        assertEquals(List.of(START.toString(), NOW.minusSeconds(10).toString()), times,
                "matched lines older than the window are left out too");
    }

    /** A previous evaluation whose window ended 1200 seconds before now, as after a late evaluation. */
    private static TriggerState endedLongAgo(Monitor monitor) {
        TriggerState prior = new TriggerState();
        prior.setMonitorId(monitor.getId());
        prior.setLastValueJson("{\"windowEnd\":\"" + NOW.minusSeconds(1_200) + "\"}");
        return prior;
    }

    /** The review's case: a monitor with an unreadable config dropped the judged end it had. */
    @Test
    void anUnreadableConfigKeepsTheJudgedEnd() throws Exception {
        Monitor monitor = database.logMonitor("broken", "{\"threshold\": -1}");
        Instant through = NOW.minusSeconds(40);
        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, NOW, SettingsService.get(),
                judgedThrough(monitor, through));
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, outcome.getResult());
        assertTrue(value(outcome).path("invalidConfig").asBoolean());
        assertEquals(through.toString(), value(outcome).path("judgedThrough").asText());
    }

    /** A previous evaluation that judged every window ending up to {@code end}. */
    private static TriggerState judgedThrough(Monitor monitor, Instant end) {
        TriggerState prior = new TriggerState();
        prior.setMonitorId(monitor.getId());
        prior.setLastValueJson("{\"judgedThrough\":\"" + end + "\"}");
        return prior;
    }

    /**
     * Two lines 200 seconds apart, either side of where the previous
     * evaluation judged through 400 seconds ago, are 2 within 300 seconds:
     * the windows ending since then reach back over that end, so they are
     * judged too.
     */
    @Test
    void aWindowReachingBackOverThePreviousEndIsJudged() throws Exception {
        database.collectorIntervalSeconds(30);
        Monitor monitor = database.logMonitor("pair", "{\"threshold\": 2}");
        Instant previous = NOW.minusSeconds(400);
        rows(monitor, stretch(500, 300));
        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, NOW, SettingsService.get(),
                judgedThrough(monitor, previous));
        assertEquals(EvaluationOutcome.Result.BREACH, outcome.getResult(), outcome.getValueJson());
        assertEquals(2, value(outcome).get("count").asLong());
    }

    /** With no row past what was judged, nothing is judged again. */
    @Test
    void anEvaluationWithNothingNewlyCoveredJudgesNothing() throws Exception {
        database.collectorIntervalSeconds(30);
        Monitor monitor = database.logMonitor("errors", "{\"threshold\": 1}");
        rows(monitor, stretch(100));
        EvaluationOutcome first = LogEventsEvaluator.evaluate(monitor, NOW, SettingsService.get(), endedLongAgo(monitor));
        assertEquals(EvaluationOutcome.Result.BREACH, first.getResult());
        Instant through = Instant.parse(value(first).get("judgedThrough").asText());
        EvaluationOutcome again = LogEventsEvaluator.evaluate(monitor, NOW.plusSeconds(15), SettingsService.get(),
                judgedThrough(monitor, through));
        assertTrue(LogEventsEvaluator.judgedNothing(again), again.getValueJson());
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, again.getResult(), "neither a breach nor an OK");
    }

    /**
     * Two days of catch-up over a day-long window is 172,800 windows over
     * three days of rows: one pass over the seconds and rows, not one per
     * window.
     */
    @Test
    void twoDaysOfCatchUpOverADayLongWindowIsOnePass() throws Exception {
        database.collectorIntervalSeconds(30);
        Monitor monitor = database.logMonitor("daily", "{\"windowSeconds\": 86400, \"threshold\": 5}");
        rows(monitor, every("node-a", NOW.minusSeconds(3 * 86_400), NOW, 30));
        // On this thread: the database stand-in is a mock that other threads don't see.
        assertTimeout(Duration.ofSeconds(20), () -> {
            EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, NOW, SettingsService.get(),
                    judgedThrough(monitor, NOW.minusSeconds(2 * 86_400)));
            assertEquals(2 * 86_400, value(outcome).path("windows").asLong(), outcome.getValueJson());
            assertEquals(EvaluationOutcome.Result.OK, outcome.getResult(), outcome.getValueJson());
        });
    }

    /**
     * Covering rows every 30 seconds from 1600 to 10 seconds ago (the windows
     * judged reach back a window before the previous end), plus a row holding
     * a line at each given age.
     */
    private static MatchSample[] stretch(int... ages) {
        List<MatchSample> rows = new ArrayList<>(List.of(every("node-a", NOW.minusSeconds(1_600), NOW, 30)));
        for (int age : ages) {
            Instant line = NOW.minusSeconds(age);
            rows.add(row("node-a", line.plusSeconds(1), 1, matches("node-a", line)));
        }
        return rows.toArray(new MatchSample[0]);
    }

    /**
     * After a late evaluation, every 300-second window ending in the 1190
     * seconds since the last judged end is judged, those reaching back over
     * it included. "At least 3 in 300 seconds" keeps its meaning: three lines
     * 400 seconds apart are not 3 in 300 seconds.
     */
    @Test
    void aLongStretchBreachesAtLeastOnlyWhereAWindowLongPartHoldsTheThreshold() throws Exception {
        database.collectorIntervalSeconds(30);
        Monitor spread = database.logMonitor("spread", "{\"threshold\": 3, \"includeMatches\": true}");
        rows(spread, stretch(1_100, 700, 300));
        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(spread, NOW, SettingsService.get(), endedLongAgo(spread));
        JsonNode value = value(outcome);
        assertEquals(EvaluationOutcome.Result.OK, outcome.getResult(), outcome.getValueJson());
        assertEquals(1, value.get("count").asLong(), "the most in any 300 seconds");
        assertEquals(3, value.get("spanCount").asLong(), "every line since the previous window");
        assertEquals(300, value.get("windowSeconds").asInt());
        assertEquals(NOW.minusSeconds(1_200).toString(), value.get("spanStart").asText());
        assertEquals(1_190, value.get("windows").asLong(), "one window for each second ended since");
        assertEquals(NOW.minusSeconds(310).toString(), value.get("windowStart").asText(),
                "the latest window holding the most lines");

        Monitor burst = database.logMonitor("burst", "{\"threshold\": 3, \"includeMatches\": true}");
        rows(burst, stretch(1_100, 900, 850, 700, 300));
        outcome = LogEventsEvaluator.evaluate(burst, NOW, SettingsService.get(), endedLongAgo(burst));
        value = value(outcome);
        assertEquals(EvaluationOutcome.Result.BREACH, outcome.getResult(), outcome.getValueJson());
        assertEquals(3, value.get("count").asLong());
        assertEquals(5, value.get("spanCount").asLong());
        assertEquals(NOW.minusSeconds(900).toString(), value.get("windowStart").asText(),
                "the latest 300 seconds holding 900, 850 and 700");
        assertEquals(NOW.minusSeconds(600).toString(), value.get("windowEnd").asText());
        List<String> times = new ArrayList<>();
        value.get("matches").forEach(line -> times.add(line.get("time").asText()));
        assertEquals(List.of(NOW.minusSeconds(900).toString(), NOW.minusSeconds(850).toString(),
                NOW.minusSeconds(700).toString()), times, "the matched lines are the deciding window's");
        // From the first window's start, 299 seconds before the previous end, to the newest second covered.
        assertEquals("3 matching log lines in 300s, within the last 1489s (at least 3)", outcome.getMessage());

        Monitor each = database.logMonitor("each", "{\"condition\": \"EACH\"}");
        rows(each, stretch(1_150));
        assertEquals(EvaluationOutcome.Result.BREACH,
                LogEventsEvaluator.evaluate(each, NOW, SettingsService.get(), endedLongAgo(each)).getResult(),
                "each occurrence, as a problem, is at least 1 anywhere in the stretch");
    }

    /**
     * "At most 0 in 300 seconds" after a late evaluation: a quiet 300 seconds
     * in any window judged makes the condition true, though the stretch as a
     * whole has lines. When every 300 seconds has a line, it is false.
     */
    @Test
    void aQuietWindowLongPartOfALongStretchMakesAtMostTrue() throws Exception {
        database.collectorIntervalSeconds(30);
        Monitor gap = database.logMonitor("gap", HEARTBEAT);
        rows(gap, stretch(1_150, 800, 500, 250, 50));
        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(gap, NOW, SettingsService.get(), endedLongAgo(gap));
        JsonNode value = value(outcome);
        assertEquals(EvaluationOutcome.Result.BREACH, outcome.getResult(), outcome.getValueJson());
        assertEquals(0, value.get("count").asLong());
        assertEquals(NOW.minusSeconds(1_100).toString(), value.get("windowStart").asText(),
                "the latest quiet 300 seconds, between the lines at 1150 and 800");

        Monitor steady = database.logMonitor("steady", HEARTBEAT);
        rows(steady, stretch(1_550, 1_350, 1_150, 950, 750, 550, 350, 150));
        outcome = LogEventsEvaluator.evaluate(steady, NOW, SettingsService.get(), endedLongAgo(steady));
        assertEquals(EvaluationOutcome.Result.OK, outcome.getResult(), outcome.getValueJson());
        assertEquals(1, value(outcome).get("count").asLong(), "the fewest in any 300 seconds");
    }

    private static final String HEARTBEAT = "{\"condition\": \"AT_MOST\", \"threshold\": 0}";

    /** Zero-count rows from one node every {@code step} seconds, from {@code first} up to {@code last}. */
    private static MatchSample[] every(String node, Instant first, Instant last, int step) {
        List<MatchSample> rows = new ArrayList<>();
        for (Instant at = first; !at.isAfter(last); at = at.plusSeconds(step)) {
            rows.add(row(node, at, 0));
        }
        return rows.toArray(new MatchSample[0]);
    }

    @Test
    void aNewHeartbeatCannotFireUntilItHasCountedAFullWindow() {
        Monitor monitor = database.logMonitor("heartbeat",
                "{\"condition\": \"AT_MOST\", \"threshold\": 0, \"windowSeconds\": 60}");
        // The first flush after the save, 71 milliseconds before this evaluation.
        rows(monitor, row("node-a", NOW.minusMillis(71), 0));
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, result(monitor));
    }

    @Test
    void oneOldZeroRowIsNoProofThatNothingMatched() {
        Monitor monitor = database.logMonitor("heartbeat", HEARTBEAT);
        // Later flushes are missing: no row at the window's start, and none near now.
        rows(monitor, row("node-a", NOW.minusSeconds(298), 0));
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, result(monitor));
    }

    @Test
    void aStalledNodeBesideAReportingOneLeavesTheWindowIncomplete() {
        Monitor monitor = database.logMonitor("heartbeat", HEARTBEAT);
        rows(monitor, every("node-a", START.minusSeconds(30), NOW, 30));
        rows(monitor, every("node-b", START.minusSeconds(30), START.plusSeconds(30), 30));
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, result(monitor),
                "node-b stopped writing 270 seconds ago");
    }

    @Test
    void aNodeThatWroteJustBeforeTheWindowAndStoppedLeavesItIncomplete() {
        Monitor monitor = database.logMonitor("heartbeat", HEARTBEAT);
        rows(monitor, every("node-a", START.minusSeconds(30), NOW, 30));
        rows(monitor, row("node-b", START.minusSeconds(50), 0));
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, result(monitor));
    }

    @Test
    void aGapLongerThanTwoCollectorIntervalsInsideTheWindowLeavesItIncomplete() {
        Monitor monitor = database.logMonitor("heartbeat", HEARTBEAT);
        rows(monitor, every("node-a", START.minusSeconds(30), START.plusSeconds(90), 30));
        rows(monitor, every("node-a", START.plusSeconds(151), NOW, 30));
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, result(monitor), "61 seconds between two rows");
    }

    @Test
    void everyNodeCoveringTheStartTheMiddleAndTheEndIsEvidenceThatNothingMatched() throws Exception {
        Monitor heartbeat = database.logMonitor("heartbeat", HEARTBEAT);
        rows(heartbeat, every("node-a", START.minusSeconds(30), NOW, 30));
        rows(heartbeat, every("node-b", START.minusSeconds(45), NOW.minusSeconds(15), 30));
        assertEquals(EvaluationOutcome.Result.BREACH, result(heartbeat), "both nodes covered the whole window");

        Monitor errors = database.logMonitor("errors", "{\"threshold\": 1}");
        rows(errors, every("node-a", START.minusSeconds(60), NOW.minusSeconds(60), 60));
        assertEquals(EvaluationOutcome.Result.OK, result(errors),
                "rows exactly two intervals apart, the first exactly two before the start and the last two before now");
    }

    /**
     * Defaults: rows every 30 seconds, an evaluation every 60, a 60-second
     * window. The row that holds a line is written up to a collector interval
     * after the line, so the window must end where the rows end.
     */
    @Test
    void aLineLoggedJustBeforeAnEvaluationIsCountedByTheNextOne() throws Exception {
        Monitor monitor = database.logMonitor("errors", "{\"windowSeconds\": 60}");
        Instant tick = NOW.minusSeconds(60);
        Instant line = tick.minusSeconds(10);
        rows(monitor, every("node-a", tick.minusSeconds(110), tick.minusSeconds(20), 30));
        rows(monitor, late("node-a", tick.plusSeconds(10), line), row("node-a", tick.plusSeconds(40), 0));

        assertEquals(0, value(LogEventsEvaluator.evaluate(monitor, tick)).get("count").asLong(),
                "at the tick no row holds the line yet");
        EvaluationOutcome next = LogEventsEvaluator.evaluate(monitor, NOW);
        assertEquals(1, value(next).get("count").asLong(), "the next evaluation counts it");
        assertEquals(EvaluationOutcome.Result.BREACH, next.getResult());
    }

    @Test
    void aLineLoggedJustAfterAnEvaluationIsCountedByTheNextOne() throws Exception {
        Monitor monitor = database.logMonitor("errors", "{\"windowSeconds\": 60}");
        Instant tick = NOW.minusSeconds(60);
        rows(monitor, every("node-a", tick.minusSeconds(110), tick.plusSeconds(10), 30));
        rows(monitor, late("node-a", tick.plusSeconds(40), tick.plusSeconds(10)));

        EvaluationOutcome next = LogEventsEvaluator.evaluate(monitor, NOW);
        assertEquals(1, value(next).get("count").asLong());
        assertEquals(EvaluationOutcome.Result.BREACH, next.getResult());
    }

    @Test
    void theWindowEndsAtTheOldestReportingNodesNewestRowAndAStalledNodeDoesNotHoldItBack() throws Exception {
        Monitor monitor = database.logMonitor("errors", "{\"threshold\": 2}");
        rows(monitor, every("node-a", NOW.minusSeconds(365), NOW.minusSeconds(35), 30));
        rows(monitor, late("node-a", NOW.minusSeconds(5), NOW.minusSeconds(30), NOW.minusSeconds(15)));
        rows(monitor, every("node-b", NOW.minusSeconds(385), NOW.minusSeconds(25), 30));
        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, NOW);
        assertEquals(1, value(outcome).get("count").asLong(),
                "node-b has counted up to 25 seconds ago, so the line 15 seconds ago waits for the next evaluation");
        assertEquals(EvaluationOutcome.Result.OK, outcome.getResult());

        rows(monitor, every("node-c", NOW.minusSeconds(385), NOW.minusSeconds(205), 30));
        EvaluationOutcome stalled = LogEventsEvaluator.evaluate(monitor, NOW);
        assertEquals(1, value(stalled).get("count").asLong(), "node-c stopped 205 seconds ago and moves nothing");
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, stalled.getResult(), "but the window is incomplete");
    }

    @Test
    void linesLoggedBeforeTheMonitorWasSavedDoNotCountEvenInARowWrittenAfterTheSave() throws Exception {
        Monitor monitor = database.logMonitor("errors", "{\"threshold\": 5}");
        Instant saved = NOW.minusSeconds(100);
        monitor.setUpdatedTime(saved.plusMillis(400));
        // A flush that listed the monitors before the save and stamped its row after it.
        rows(monitor, late("node-a", saved.plusSeconds(1), saved.minusSeconds(5), saved.plusMillis(200),
                saved.plusSeconds(3)), row("node-a", NOW, 0));

        assertEquals(2, value(LogEventsEvaluator.evaluate(monitor, NOW)).get("count").asLong(),
                "the line from before the save is left out; the save's own second still counts");
    }

    @Test
    void matchesAreTheNewestTenAcrossNodesOldestFirst() throws Exception {
        Monitor monitor = database.logMonitor("errors", "{\"threshold\": 100, \"includeMatches\": true}");
        Instant t = START.plusSeconds(30);
        // node-b's flushes interleave with node-a's, and one of its lines is newer than node-a's last row, so
        // after the window's end: it waits for the next window.
        rows(monitor,
                row("node-a", t, 3, matches("node-a", t.minusSeconds(20), t.minusSeconds(10), t.minusSeconds(1))),
                row("node-a", t.plusSeconds(30), 4, matches("node-a", t.plusSeconds(2), t.plusSeconds(4),
                        t.plusSeconds(6), t.plusSeconds(8))),
                row("node-a", t.plusSeconds(60), 0),
                row("node-a", t.plusSeconds(90), 2, matches("node-a", t.plusSeconds(61), t.plusSeconds(62))),
                row("node-b", t.plusSeconds(45), 3, matches("node-b", t.plusSeconds(20), t.plusSeconds(21),
                        t.plusSeconds(22))),
                row("node-b", t.plusSeconds(100), 2, matches("node-b", t.plusSeconds(70), t.plusSeconds(99))),
                row("node-c", t.plusSeconds(100), 0));

        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, t.plusSeconds(100));
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, outcome.getResult(),
                "12 is under 100, and no node has a row at the window's start");
        JsonNode value = value(outcome);
        assertEquals(12, value.get("count").asLong(), "node-b's last row counted after the window's end");
        List<String> times = new ArrayList<>();
        value.get("matches").forEach(line -> times.add(line.get("time").asText()));
        List<String> expected = new ArrayList<>();
        for (int offset : new int[] {2, 4, 6, 8, 20, 21, 22, 61, 62, 70}) {
            expected.add(t.plusSeconds(offset).toString());
        }
        assertEquals(expected, times);
        assertEquals("node-b at " + t.plusSeconds(70), value.get("matches").get(9).get("message").asText());
    }

    @Test
    void matchesAreReadFromEachNodesNewestRowsNeverFromTheWholeWindow() {
        Monitor monitor = database.logMonitor("errors",
                "{\"threshold\": 1000000, \"windowSeconds\": 86400, \"includeMatches\": true}");
        MatchSample[] many = new MatchSample[200];
        for (int i = 0; i < many.length; i++) {
            Instant time = NOW.minusSeconds(30L * i);
            many[i] = row("node-a", time, 1, matches("node-a", time.minusSeconds(1)));
        }
        rows(monitor, many);
        rows(monitor, row("node-b", NOW.minusSeconds(86_000), 0));
        try (MockedStatic<MatchSampleRepository> repository = mockStatic(MatchSampleRepository.class, CALLS_REAL_METHODS)) {
            EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, NOW);
            assertEquals(10, outcome.getValueJson().split("\"time\"").length - 1);
            repository.verify(() -> MatchSampleRepository.listRecentSamples(
                    eq(monitor.getId()), eq("node-a"), any(), any(), eq(10)), times(1));
            repository.verify(() -> MatchSampleRepository.listRecentSamples(
                    anyInt(), eq("node-b"), any(), any(), anyInt()), never());
        }
    }

    @Test
    void includedMatchesWithNoMatchesInTheWindowAreAnEmptyList() throws Exception {
        Monitor monitor = database.logMonitor("errors", "{\"includeMatches\": true}");
        rows(monitor, row("node-a", START.plusSeconds(10), 0), row("node-a", NOW.minusSeconds(10), 0));
        JsonNode value = value(LogEventsEvaluator.evaluate(monitor, NOW));
        assertTrue(value.get("matches").isArray());
        assertEquals(0, value.get("matches").size());
    }

    @Test
    void anUnreadableStoredMatchesValueIsSkipped() throws Exception {
        Monitor monitor = database.logMonitor("errors", "{\"includeMatches\": true}");
        rows(monitor, row("node-a", NOW.minusSeconds(40), 1, "{not json"),
                row("node-a", NOW.minusSeconds(10), 1, matches("node-a", NOW.minusSeconds(11))));
        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, NOW);
        assertEquals(EvaluationOutcome.Result.BREACH, outcome.getResult());
        assertEquals(1, value(outcome).get("matches").size());
    }

    @Test
    void anInvalidStoredConfigIsInsufficientDataNotAnException() throws Exception {
        Monitor monitor = database.logMonitor("broken", "{\"windowSeconds\": -5}");
        rows(monitor, row("node-a", NOW.minusSeconds(10), 9));
        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, NOW);
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, outcome.getResult());
        assertTrue(value(outcome).get("invalidConfig").asBoolean());
    }

    @Test
    void theEvaluatorReadsNothingButItsOwnMonitor() {
        Monitor mine = database.logMonitor("mine", "{}");
        Monitor other = database.logMonitor("other", "{}");
        rows(other, row("node-a", NOW.minusSeconds(10), 50));
        rows(mine, every("node-a", START.minusSeconds(30), NOW, 30));
        assertEquals(EvaluationOutcome.Result.OK, result(mine), "another monitor's matches are not this monitor's");
        assertEquals(EvaluationOutcome.Result.BREACH, result(other));
    }
}
