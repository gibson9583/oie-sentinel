/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.log;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.SimpleMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;

import com.fasterxml.jackson.databind.JsonNode;
import com.mirth.connect.server.controllers.ConfigurationController;
import com.mirth.connect.server.logging.MirthLog4jFilter;

import org.openintegrationengine.plugins.sentinel.server.db.AlertEventRepository;
import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;
import org.openintegrationengine.plugins.sentinel.server.db.MatchSampleRepository;
import org.openintegrationengine.plugins.sentinel.server.db.MonitorRepository;
import org.openintegrationengine.plugins.sentinel.server.db.NodeLeaseRepository;
import org.openintegrationengine.plugins.sentinel.server.evaluate.EvaluationOutcome;
import org.openintegrationengine.plugins.sentinel.server.evaluate.LogEventsEvaluator;
import org.openintegrationengine.plugins.sentinel.server.service.MonitorService;
import org.openintegrationengine.plugins.sentinel.server.service.SentinelAuditLog;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.shared.SentinelServletInterface;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertEvent;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertKind;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertStatus;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.MonitorType;
import org.openintegrationengine.plugins.sentinel.shared.model.SentinelSettings;
import org.openintegrationengine.plugins.sentinel.shared.model.Severity;
import org.openintegrationengine.plugins.sentinel.shared.model.SubjectType;
import org.openintegrationengine.plugins.sentinel.shared.model.TriggerState;

/** The per-node flush against the real Derby schema and mapper: count rows, their completeness, and notifications. */
class LogMatchFlushJobTest {

    private static final String EACH_NOTIFICATION = "{\"condition\": \"EACH\", \"outcome\": \"NOTIFICATION\"}";

    private LogMatchTestDatabase database;
    private LoggerContext context;
    private LogPipeline pipeline;

    @BeforeEach
    void setup() throws Exception {
        LogEventAppender.detach();
        database = new LogMatchTestDatabase();
        context = LogEventAppenderTest.engineLikeContext();
        pipeline = new LogPipeline(new MirthLog4jFilter(), System::nanoTime);
        // A stop's final flush runs on this thread, where the database mocks apply.
        pipeline.runFinalFlushWith(Runnable::run);
    }

    @AfterEach
    void cleanup() throws Exception {
        pipeline.stop();
        context.stop();
        database.close();
    }

    private void counting() {
        LogEventAppender.attach(context, pipeline.queue());
        pipeline.matcher().start();
    }

    /** The real start, with the engine's log4j context replaced by the test's. */
    private void start() {
        try (MockedStatic<LogEventAppender> appender = mockStatic(LogEventAppender.class, CALLS_REAL_METHODS)) {
            appender.when(LogEventAppender::engineContext).thenReturn(context);
            pipeline.start(1_000);
        }
    }

    private void flush() {
        LogMatchFlushJob.flush(pipeline, "node-a");
    }

    /** A flush at a given time; its rows say how far counting had reached by then. */
    private void flushAt(Instant at) {
        LogMatchFlushJob.flush(pipeline, "node-a", () -> at);
    }

    private void matched(Level level, String logger, String message, long timeMillis) {
        pipeline.counter().record(new LogQueue.Line(timeMillis, level, logger, message, null));
    }

    /** A monitor's rows, oldest first. */
    private List<MatchSample> rows(Monitor monitor) {
        List<MatchSample> rows = new ArrayList<>();
        try (Connection connection = database.connection(); Statement sql = connection.createStatement();
                ResultSet result = sql.executeQuery("SELECT id, node_id, channel_id, sample_time, match_count, "
                        + "samples_json, complete FROM sentinel_match_sample WHERE monitor_id = " + monitor.getId()
                        + " ORDER BY sample_time, id")) {
            while (result.next()) {
                rows.add(new MatchSample(result.getLong(1), result.getString(2), monitor.getId(), result.getString(3),
                        result.getTimestamp(4).toInstant(), result.getLong(5), result.getString(6), result.getBoolean(7)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return rows;
    }

    private static List<Long> counts(List<MatchSample> rows) {
        return rows.stream().map(MatchSample::matchCount).toList();
    }

    private static List<Boolean> completes(List<MatchSample> rows) {
        return rows.stream().map(MatchSample::complete).toList();
    }

    /** A monitor's notifications, newest first. */
    private static List<AlertEvent> notifications(Monitor monitor) {
        return AlertEventRepository.listRecentAlertEvents(1_000, AlertKind.NOTIFICATION).stream()
                .filter(event -> monitor.getId().equals(event.getMonitorId())).toList();
    }

    /**
     * Runs a flush that reads this monitor without a severity, so the database
     * refuses its notification rows (the column is NOT NULL) in the middle of
     * the batch.
     */
    private static void refusingNotificationsOf(Monitor refused, Runnable flush) {
        try (MockedStatic<MonitorRepository> monitors = mockStatic(MonitorRepository.class, CALLS_REAL_METHODS)) {
            monitors.when(() -> MonitorRepository.listMonitors(any(), any(), any(), any())).thenAnswer(call -> {
                @SuppressWarnings("unchecked")
                List<Monitor> listed = (List<Monitor>) call.callRealMethod();
                listed.stream().filter(monitor -> refused.getId().equals(monitor.getId()))
                        .forEach(monitor -> monitor.setSeverity(null));
                return listed;
            });
            flush.run();
        }
    }

    private void sql(String statement) throws SQLException {
        try (Connection connection = database.connection(); Statement sql = connection.createStatement()) {
            sql.execute(statement);
        }
    }

    @Test
    void everyEnabledLogMonitorGetsOneRowPerFlushWithItsCountAndSamples() throws Exception {
        counting();
        Monitor errors = database.logMonitor("errors", "{}");
        Monitor scripts = database.logMonitor("script lines",
                "{\"minLevel\": \"DEBUG\", \"loggerPrefix\": \"transformer\", \"includeMatches\": true}");
        Monitor disabled = database.logMonitor("disabled", "{}");
        MonitorRepository.setMonitorEnabled(disabled.getId(), false);
        Monitor broken = database.logMonitor("broken", "{\"threshold\": 0}");

        flush();
        assertEquals(List.of(0L), counts(rows(errors)), "a zero count is written, so no row means no data");
        assertEquals(List.of(0L), counts(rows(scripts)));
        assertEquals(List.of(), rows(disabled));
        assertEquals(List.of(), rows(broken), "an invalid config is not counted, so it has no data");

        // A kept line shows the time it counts at, which is never before what the last row covered, so the
        // line with its own time shown is from after that.
        matched(Level.ERROR, "com.example.Engine", "boom", 1L);
        matched(Level.DEBUG, "transformer", "MSH|^~\\&|A", Instant.parse("2099-11-21T12:00:00.007Z").toEpochMilli());
        Instant before = Instant.now();
        flush();

        MatchSample errorRow = rows(errors).get(1);
        assertEquals(1L, errorRow.matchCount());
        assertEquals("node-a", errorRow.nodeId());
        assertNull(errorRow.channelId());
        assertNull(errorRow.samplesJson());
        assertEquals(before.minusMillis(LogPipeline.APPENDER_MARGIN_MILLIS).truncatedTo(ChronoUnit.SECONDS),
                errorRow.sampleTime().truncatedTo(ChronoUnit.SECONDS),
                "with nothing waiting, a row covers up to the appender margin before the flush");

        JsonNode samples = Json.mapper().readTree(rows(scripts).get(1).samplesJson());
        assertEquals(1, samples.size());
        assertEquals("{\"time\":\"2099-11-21T12:00:00.007Z\",\"node\":\"node-a\",\"level\":\"DEBUG\","
                + "\"logger\":\"transformer\",\"message\":\"MSH|^~\\\\&|A\"}", samples.get(0).toString());
    }

    @Test
    void rowsAreIncompleteAfterAStartAfterDroppedLinesAndAfterAnInternalError() {
        Monitor monitor = database.logMonitor("errors", "{}");
        start();
        flush();
        flush();

        pipeline.matcher().stop(2_000);
        pipeline.resize(100);
        for (int i = 0; i < 105; i++) {
            pipeline.queue().offer(LogQueueTest.event(Level.ERROR, "x", "line " + i));
        }
        pipeline.matcher().start();
        flush();
        flush();

        pipeline.queue().internalError();
        flush();
        flush();

        pipeline.stop();
        start();
        flush();
        assertEquals(List.of(false, true, false, true, false, true, false, false), completes(rows(monitor)),
                "the stop's own row is incomplete too");
    }

    @Test
    void rowsAreWrittenButIncompleteWhileDetachedOrWhileTheMatcherIsNotAlive() {
        Monitor monitor = database.logMonitor("errors", "{}");
        pipeline.matcher().start();
        flush();
        assertTrue(pipeline.notCountingReason().contains("appender"), pipeline.notCountingReason());

        pipeline.matcher().stop(2_000);
        LogEventAppender.attach(context, pipeline.queue());
        matched(Level.ERROR, "x", "counted before the matcher stopped", 1L);
        flush();
        assertTrue(pipeline.notCountingReason().contains("not running"), pipeline.notCountingReason());

        pipeline.matcher().start();
        flush();
        assertNull(pipeline.notCountingReason());
        assertEquals(List.of(0L, 1L, 0L), counts(rows(monitor)));
        assertEquals(List.of(false, false, true), completes(rows(monitor)));
    }

    @Test
    void aTimedOutPatternCheckMarksOnlyThatMonitorsRowIncomplete() {
        counting();
        Monitor slow = database.logMonitor("slow", "{\"pattern\": \"((x+)+)+y\"}");
        Monitor plain = database.logMonitor("plain", "{}");
        flush();
        pipeline.counter().record(new LogQueue.Line(1L, Level.ERROR, "x", "x".repeat(40), null));
        flush();
        assertEquals(List.of(false, false), completes(rows(slow)));
        assertEquals(List.of(false, true), completes(rows(plain)));
    }

    @Test
    void eachOccurrenceBecomesAClosedPendingNotificationAtTheLinesTime() throws Exception {
        counting();
        Monitor bare = database.logMonitor("bare", EACH_NOTIFICATION);
        Monitor withMatches = database.logMonitor("with matches",
                "{\"condition\": \"EACH\", \"outcome\": \"NOTIFICATION\", \"includeMatches\": true}");
        flush();
        Instant at = Instant.parse("2099-11-21T12:00:00.007Z");
        matched(Level.ERROR, "com.example.Engine", "boom", at.toEpochMilli());
        flush();

        List<AlertEvent> written = notifications(bare);
        assertEquals(1, written.size());
        AlertEvent notification = written.get(0);
        assertEquals(AlertKind.NOTIFICATION, notification.getKind());
        assertEquals(SubjectType.SERVER, notification.getSubjectType());
        assertNull(notification.getChannelId());
        assertEquals(Severity.HIGH, notification.getSeverity());
        assertEquals(AlertStatus.RESOLVED, notification.getStatus());
        assertTrue(notification.isProblemPending());
        assertFalse(notification.isResolutionPending());
        assertEquals(at, notification.getOpenedTime());
        assertEquals(at, notification.getResolvedTime());
        assertEquals("Matching ERROR log line from com.example.Engine", notification.getMessage());
        assertEquals("{\"condition\":\"EACH\",\"count\":1,\"node\":\"node-a\"}", notification.getDetailsJson());

        JsonNode details = Json.mapper().readTree(notifications(withMatches).get(0).getDetailsJson());
        assertEquals("{\"time\":\"2099-11-21T12:00:00.007Z\",\"node\":\"node-a\",\"level\":\"ERROR\","
                + "\"logger\":\"com.example.Engine\",\"message\":\"boom\"}", details.path("matches").get(0).toString());
        assertEquals(List.of(0L, 1L), counts(rows(bare)), "the counts are written as for any Log monitor");
    }

    @Test
    void occurrencesPastTheCapAreSentAsOneSummary() throws Exception {
        counting();
        Monitor monitor = database.logMonitor("each", EACH_NOTIFICATION);
        flush();
        for (int i = 0; i < LogMatchCounter.MAX_OCCURRENCES + 3; i++) {
            matched(Level.ERROR, "x", "line " + i, 1_000L + i);
        }
        Instant before = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        flush();

        List<AlertEvent> written = notifications(monitor);
        assertEquals(LogMatchCounter.MAX_OCCURRENCES + 1, written.size());
        AlertEvent summary = written.get(0);
        assertEquals("3 more matching log lines on node-a were not sent one by one (limit 100 per collector run)",
                summary.getMessage());
        assertEquals(3, Json.mapper().readTree(summary.getDetailsJson()).path("notSentIndividually").asLong());
        assertFalse(summary.getOpenedTime().isBefore(before), "the summary is opened at the flush, not at a line");
    }

    @Test
    void aFlushWritesItsNotificationsInOneBatchNotOneInsertEach() {
        counting();
        Monitor monitor = database.logMonitor("each", EACH_NOTIFICATION);
        flush();
        matched(Level.ERROR, "x", "first", 1L);
        matched(Level.ERROR, "x", "second", 2L);
        matched(Level.ERROR, "x", "third", 3L);
        try (MockedStatic<AlertEventRepository> alerts = mockStatic(AlertEventRepository.class, CALLS_REAL_METHODS)) {
            flush();
            alerts.verify(() -> AlertEventRepository.insertAlertEvent(any()), never());
        }
        assertEquals(3, notifications(monitor).size());
    }

    @Test
    void aFailedNotificationWriteWritesNothingAndKeepsEverythingForTheNextFlush() {
        counting();
        Monitor monitor = database.logMonitor("each", EACH_NOTIFICATION);
        Monitor refused = database.logMonitor("refused", EACH_NOTIFICATION);
        flush();
        matched(Level.ERROR, "x", "first", 1L);
        matched(Level.ERROR, "x", "second", 2L);
        refusingNotificationsOf(refused, this::flush);
        assertEquals(List.of(), notifications(monitor), "the batch rolled back with the refused rows");
        assertEquals(List.of(0L), counts(rows(monitor)), "no counts without their notifications");

        flush();
        assertEquals(2, notifications(monitor).size());
        assertEquals(2, notifications(refused).size());
        assertEquals(List.of(0L, 2L), counts(rows(monitor)));
    }

    @Test
    void aFailedCountWriteIsLoggedOnceAndKeepsTheCountsButNotTheNotifications() throws Exception {
        counting();
        Monitor monitor = database.logMonitor("each", EACH_NOTIFICATION);
        flush();
        matched(Level.ERROR, "x", "one", 1L);
        matched(Level.ERROR, "x", "two", 2L);

        sql("RENAME TABLE sentinel_match_sample TO sentinel_match_sample_away");
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream original = System.err;
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        try {
            flush();
        } finally {
            System.setErr(original);
            sql("RENAME TABLE sentinel_match_sample_away TO sentinel_match_sample");
        }
        String output = err.toString(StandardCharsets.UTF_8);
        assertEquals(1, output.lines().filter(line -> line.contains(" ERROR ") && line.contains("match sample")).count(),
                output);
        assertEquals(2, notifications(monitor).size());

        matched(Level.ERROR, "x", "three", 3L);
        flush();
        assertEquals(List.of(0L, 3L), counts(rows(monitor)));
        assertEquals(3, notifications(monitor).size(), "the first two are not written again");
    }

    @Test
    void aCountRetriedAfterAFailedCountWriteStaysIncompleteWhenALineWasDropped() throws Exception {
        Monitor monitor = database.logMonitor("errors", "{}");
        start();
        flush();
        flush();
        droppedOneOf101();

        sql("RENAME TABLE sentinel_match_sample TO sentinel_match_sample_away");
        try {
            flush();
        } finally {
            sql("RENAME TABLE sentinel_match_sample_away TO sentinel_match_sample");
        }
        flush();
        assertEquals(List.of(0L, 0L, 100L), counts(rows(monitor)), "101 lines, one dropped");
        assertEquals(List.of(false, true, false), completes(rows(monitor)));
    }

    @Test
    void aCountRetriedAfterAFailedNotificationWriteStaysIncompleteWhenALineWasDropped() {
        Monitor monitor = database.logMonitor("each", EACH_NOTIFICATION);
        start();
        flush();
        flush();
        droppedOneOf101();

        refusingNotificationsOf(monitor, this::flush);
        flush();
        assertEquals(List.of(0L, 0L, 100L), counts(rows(monitor)), "101 lines, one dropped");
        assertEquals(List.of(false, true, false), completes(rows(monitor)));
        assertEquals(100, notifications(monitor).size());
    }

    /**
     * Offers 101 ERROR lines to a queue with room for 100, so one is dropped,
     * and counts the 100 on this thread. The matcher runs again afterwards, so
     * only the drop can make the next row incomplete.
     */
    private void droppedOneOf101() {
        pipeline.matcher().stop(2_000);
        pipeline.resize(100);
        for (int i = 0; i < 101; i++) {
            pipeline.queue().offer(LogQueueTest.event(Level.ERROR, "x", "line " + i));
        }
        for (LogQueue.Line line = pipeline.queue().poll(); line != null; line = pipeline.queue().poll()) {
            pipeline.counter().record(line);
        }
        pipeline.matcher().start();
        assertNull(pipeline.notCountingReason());
    }

    /**
     * The review's case: a heartbeat waiting in the queue at a flush. That
     * row must not say the node counted past it, or the window ends after the
     * heartbeat, finds no line in it and reports it missing.
     */
    @Test
    void aHeartbeatStillQueuedAtAFlushIsNotReportedMissing() throws Exception {
        Monitor heartbeat = database.logMonitor("heartbeat",
                "{\"condition\": \"AT_MOST\", \"threshold\": 0, \"windowSeconds\": 60}");
        // The matcher thread isn't started; the test checks queued lines itself. Log capture counts as healthy.
        LogPipeline healthy = spy(pipeline);
        doReturn(null).when(healthy).notCountingReason();
        Instant t = Instant.now().minusSeconds(300);
        LogMatchFlushJob.flush(healthy, "node-a", () -> t);
        healthy.queue().offer(heartbeatAt(t.plusSeconds(28)));
        healthy.matcher().processNext();
        LogMatchFlushJob.flush(healthy, "node-a", () -> t.plusSeconds(30));
        LogMatchFlushJob.flush(healthy, "node-a", () -> t.plusSeconds(60));
        healthy.queue().offer(heartbeatAt(t.plusSeconds(85)));
        LogMatchFlushJob.flush(healthy, "node-a", () -> t.plusSeconds(90));

        EvaluationOutcome waiting = LogEventsEvaluator.evaluate(heartbeat, t.plusSeconds(90));
        assertNotEquals(EvaluationOutcome.Result.BREACH, waiting.getResult(), waiting.getValueJson());

        healthy.matcher().processNext();
        LogMatchFlushJob.flush(healthy, "node-a", () -> t.plusSeconds(120));
        EvaluationOutcome counted = LogEventsEvaluator.evaluate(heartbeat, t.plusSeconds(120));
        assertEquals(EvaluationOutcome.Result.OK, counted.getResult(), counted.getValueJson());
        assertEquals(List.of(0L, 1L, 0L, 0L, 1L), counts(rows(heartbeat)));
    }

    /** A monitor's stored per-second counts, oldest row first. */
    private List<String> secondCounts(Monitor monitor) throws SQLException {
        List<String> stored = new ArrayList<>();
        try (Connection connection = database.connection(); Statement sql = connection.createStatement();
                ResultSet result = sql.executeQuery("SELECT second_counts FROM sentinel_match_sample WHERE monitor_id = "
                        + monitor.getId() + " ORDER BY sample_time, id")) {
            while (result.next()) {
                stored.add(result.getString(1));
            }
        }
        return stored;
    }

    private static List<String> fieldNames(String json) throws Exception {
        List<String> names = new ArrayList<>();
        Json.mapper().readTree(json).fieldNames().forEachRemaining(names::add);
        return names;
    }

    /**
     * An incomplete row keeps when its flush had drained and taken its
     * completeness, which is after its own time (where counting had reached):
     * a line it lost can be that new. A complete row keeps nothing of the kind.
     */
    @Test
    void anIncompleteRowKeepsWhenItsLossWasTaken() throws Exception {
        Monitor monitor = database.logMonitor("errors", "{}");
        LogPipeline healthy = spy(pipeline);
        doReturn(null).when(healthy).notCountingReason();
        Instant t = Instant.now().minusSeconds(300);
        LogMatchFlushJob.flush(healthy, "node-a", () -> t);
        LogMatchFlushJob.flush(healthy, "node-a", () -> t.plusSeconds(30));

        List<MatchSample> rows = rows(monitor);
        assertEquals(List.of(false, true), completes(rows), "the first row after a start is incomplete");
        List<String> stored = secondCounts(monitor);
        assertEquals(t.toEpochMilli(), Json.mapper().readTree(stored.get(0)).get("until").asLong());
        assertTrue(rows.get(0).sampleTime().isBefore(t), "the row's own time is where counting had reached");
        assertEquals(List.of(MatchSample.DEFINITION), fieldNames(stored.get(1)),
                "even a complete zero row identifies the definition it watched");
    }

    /**
     * A line the matcher fails on while a flush works out its row's time: the
     * row says counting reached past that line, so the row must be the one
     * marked incomplete. Marked on the next row instead, the loss would sit
     * before that row's interval, and the windows holding it would be judged
     * complete.
     */
    @Test
    void aLineLostWhileAFlushTakesItsTimeMakesThatRowIncomplete() {
        Monitor monitor = database.logMonitor("errors", "{}");
        LogPipeline healthy = spy(pipeline);
        doReturn(null).when(healthy).notCountingReason();
        Instant t = Instant.now().minusSeconds(300);
        LogMatchFlushJob.flush(healthy, "node-a", () -> t);
        LogMatchFlushJob.flush(healthy, "node-a", () -> t.plusSeconds(30));
        doAnswer(call -> {
            healthy.counter().internalError();
            return call.callRealMethod();
        }).when(healthy).coveredThrough(any());
        LogMatchFlushJob.flush(healthy, "node-a", () -> t.plusSeconds(60));
        doCallRealMethod().when(healthy).coveredThrough(any());
        LogMatchFlushJob.flush(healthy, "node-a", () -> t.plusSeconds(90));
        assertEquals(List.of(false, true, false, true), completes(rows(monitor)));
    }

    /**
     * A line still waiting at a flush holds the row's time back to it; the row
     * then says when it was written, so the node still counts as writing.
     */
    @Test
    void aRowABacklogHeldBackSaysWhenItWasWritten() throws Exception {
        Monitor monitor = database.logMonitor("heartbeat", "{}");
        LogPipeline healthy = spy(pipeline);
        doReturn(null).when(healthy).notCountingReason();
        Instant t = Instant.now().minusSeconds(300).truncatedTo(ChronoUnit.MILLIS);
        LogMatchFlushJob.flush(healthy, "node-a", () -> t);
        healthy.queue().offer(heartbeatAt(t.plusSeconds(5)));
        LogMatchFlushJob.flush(healthy, "node-a", () -> t.plusSeconds(30));
        healthy.matcher().processNext();
        LogMatchFlushJob.flush(healthy, "node-a", () -> t.plusSeconds(60));

        List<MatchSample> rows = rows(monitor);
        assertEquals(t.plusSeconds(5), rows.get(1).sampleTime(), "held back to the waiting line");
        List<String> stored = secondCounts(monitor);
        assertEquals(t.plusSeconds(30).toEpochMilli(), Json.mapper().readTree(stored.get(1)).get("written").asLong());
        assertFalse(stored.get(2).contains("written"), "a row written on time keeps no write time: " + stored.get(2));
    }

    private static LogEvent heartbeatAt(Instant time) {
        return Log4jLogEvent.newBuilder().setLevel(Level.ERROR).setLoggerName("heartbeat")
                .setMessage(new SimpleMessage("HEARTBEAT")).setTimeMillis(time.toEpochMilli()).build();
    }

    /**
     * The review's case: a line logged before a save, still queued when the
     * new definition is loaded, matches the new pattern. It belongs to the
     * old definition, so it neither counts nor notifies.
     */
    @Test
    void aLineQueuedBeforeASaveIsNotCountedOrSentByTheNewDefinition() throws Exception {
        Monitor monitor = database.logMonitor("deploys",
                "{\"pattern\": \"ALPHA\", \"condition\": \"EACH\", \"outcome\": \"NOTIFICATION\"}");
        Instant t = Instant.now().minusSeconds(60);
        flushAt(t); // the matcher thread isn't started; the test checks queued lines itself
        pipeline.queue().offer(Log4jLogEvent.newBuilder().setLevel(Level.ERROR).setLoggerName("deploy")
                .setMessage(new SimpleMessage("BETA deployed")).setTimeMillis(t.plusSeconds(5).toEpochMilli()).build());
        monitor.setConfigJson("{\"pattern\": \"BETA\", \"condition\": \"EACH\", \"outcome\": \"NOTIFICATION\"}");
        monitor.setUpdatedTime(t.plusSeconds(10));
        MonitorRepository.updateMonitor(monitor);
        flushAt(t.plusSeconds(12));
        assertTrue(pipeline.matcher().processNext());
        flushAt(t.plusSeconds(20));

        assertEquals(List.of(), notifications(monitor));
        assertEquals(List.of(0L, 0L, 0L), counts(rows(monitor)));
    }

    /**
     * MySQL's DATETIME stores a save at 10.4 seconds as 10. A line logged at
     * 10.2, before the save, still queued when the flush at 10.6 switches to
     * the new definition, belongs to the old one, so it isn't counted though
     * it is later than the stored save time.
     */
    @Test
    void aLineLoggedBeforeASaveIsNotCountedThoughTheStoredSaveTimeWasRoundedDown() throws Exception {
        Monitor monitor = database.logMonitor("deploys", "{\"pattern\": \"ALPHA\"}");
        Instant t = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(60);
        flushAt(t); // the matcher thread isn't started; the test checks queued lines itself
        pipeline.queue().offer(Log4jLogEvent.newBuilder().setLevel(Level.ERROR).setLoggerName("deploy")
                .setMessage(new SimpleMessage("BETA deployed")).setTimeMillis(t.plusMillis(10_200).toEpochMilli())
                .build());
        monitor.setConfigJson("{\"pattern\": \"BETA\"}");
        monitor.setUpdatedTime(t.plusSeconds(10)); // saved at 10.4, stored rounded down
        MonitorRepository.updateMonitor(monitor);
        flushAt(t.plusMillis(10_600));
        assertTrue(pipeline.matcher().processNext());
        flushAt(t.plusSeconds(20));

        assertEquals(List.of(0L, 0L, 0L), counts(rows(monitor)), "the line belongs to the old definition");
    }

    /**
     * A save while a flush is listing the monitors: that flush counts under
     * the old definition, so its rows are stamped before the save and never
     * count under the new one.
     */
    @Test
    void aMonitorSavedWhileAFlushListsTheMonitorsDoesNotCountThatFlushUnderItsNewRule() throws Exception {
        counting();
        Monitor monitor = database.logMonitor("alpha", "{\"pattern\": \"ALPHA\", \"includeMatches\": true}");
        Instant t = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(120);
        flushAt(t);
        matched(Level.ERROR, "x", "ALPHA after the save", t.plusMillis(31_500).toEpochMilli());
        AtomicReference<Instant> clock = new AtomicReference<>(t.plusSeconds(30));
        try (MockedStatic<MonitorRepository> monitors = mockStatic(MonitorRepository.class, CALLS_REAL_METHODS)) {
            monitors.when(() -> MonitorRepository.listMonitors(null, MonitorType.LOG_EVENTS, Boolean.TRUE, null))
                    .thenAnswer(call -> {
                        Object listed = call.callRealMethod();
                        Monitor saved = MonitorRepository.getMonitor(monitor.getId());
                        saved.setConfigJson("{\"pattern\": \"BETA\", \"includeMatches\": true}");
                        saved.setUpdatedTime(t.plusSeconds(31));
                        MonitorRepository.updateMonitor(saved);
                        clock.set(t.plusSeconds(32));
                        return listed;
                    });
            LogMatchFlushJob.flush(pipeline, "node-a", clock::get);
        }
        MatchSample old = rows(monitor).stream().filter(row -> row.matchCount() > 0).findFirst().orElseThrow();
        assertEquals(t.plusSeconds(31), old.sampleTime(), "the delayed match was indexed after the save");
        flushAt(t.plusSeconds(40));

        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(MonitorRepository.getMonitor(monitor.getId()),
                t.plusSeconds(40));
        assertNotEquals(EvaluationOutcome.Result.BREACH, outcome.getResult(), outcome.getValueJson());
        assertEquals(0, Json.mapper().readTree(outcome.getValueJson()).path("count").asLong());

        matched(Level.ERROR, "x", "BETA under the new rule", t.plusSeconds(42).toEpochMilli());
        flushAt(t.plusSeconds(61));
        EvaluationOutcome updated = LogEventsEvaluator.evaluate(MonitorRepository.getMonitor(monitor.getId()),
                t.plusSeconds(61));
        JsonNode matches = Json.mapper().readTree(updated.getValueJson()).path("matches");
        assertEquals(1, matches.size(), updated.getValueJson());
        assertEquals("BETA under the new rule", matches.get(0).path("message").asText());
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void anAheadCollectorCannotAttributeAnOldRuleMatchToTheSavedRule(boolean historical) throws Exception {
        counting();
        Monitor monitor = database.logMonitor("alpha", "{\"pattern\":\"ALPHA\",\"includeMatches\":true,\"windowSeconds\":60}");
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(600);
        monitor.setUpdatedTime(start.minusSeconds(60));
        MonitorRepository.updateMonitor(monitor);
        flushAt(start.minusSeconds(27)); // The collector clock is three seconds ahead of the evaluator.
        matched(Level.ERROR, "x", "ALPHA under the old rule", start.plusSeconds(2).toEpochMilli());

        AtomicReference<List<MatchSample>> old = new AtomicReference<>();
        try (var samples = mockStatic(MatchSampleRepository.class, CALLS_REAL_METHODS);
                var monitors = mockStatic(MonitorRepository.class, CALLS_REAL_METHODS)) {
            samples.when(() -> MatchSampleRepository.insertSamples(any())).thenAnswer(call -> {
                old.set(call.getArgument(0));
                if (!historical) {
                    call.callRealMethod();
                }
                return null;
            });
            monitors.when(() -> MonitorRepository.listMonitors(null, MonitorType.LOG_EVENTS, Boolean.TRUE, null))
                    .thenAnswer(call -> {
                        Object listed = call.callRealMethod();
                        Monitor saved = MonitorRepository.getMonitor(monitor.getId());
                        saved.setUpdatedTime(start.plusSeconds(1));
                        saved.setConfigJson("{\"pattern\":\"BETA\",\"includeMatches\":true,\"windowSeconds\":60}");
                        MonitorRepository.updateMonitor(saved);
                        return listed;
                    });
            flushAt(start.plusSeconds(3));
        }
        assertEquals(start.plusSeconds(2), old.get().get(0).sampleTime(), "the old row is stamped after the save");
        Monitor saved = MonitorRepository.getMonitor(monitor.getId());
        if (historical) {
            assertTrue(NodeLeaseRepository.refreshNodePresence("sentinel-presence-node-a", "node-a", 90, Map.of(),
                    () -> true));
            reportThrough(monitor, start, 10, 310);
            Instant tick = start.plusSeconds(315);
            EvaluationOutcome priorOutcome = LogEventsEvaluator.evaluate(saved, tick);
            TriggerState prior = new TriggerState();
            prior.setLastValueJson(priorOutcome.getValueJson());

            MatchSampleRepository.insertSamples(old.get());
            EvaluationOutcome retry = LogEventsEvaluator.evaluate(saved, tick, new SentinelSettings(), prior);
            assertTrue(LogEventsEvaluator.judgedNothing(retry), retry.getValueJson());
            return;
        }

        flushAt(start.plusSeconds(33)); // Switch to the newly saved rule.
        EvaluationOutcome noMatch = LogEventsEvaluator.evaluate(saved, start.plusSeconds(35));
        assertNotEquals(EvaluationOutcome.Result.BREACH, noMatch.getResult(), noMatch.getValueJson());
        assertEquals(0, Json.mapper().readTree(noMatch.getValueJson()).path("count").asLong());

        matched(Level.ERROR, "x", "BETA under the saved rule", start.plusSeconds(34).toEpochMilli());
        flushAt(start.plusSeconds(53));
        EvaluationOutcome matched = LogEventsEvaluator.evaluate(saved, start.plusSeconds(55));
        assertEquals(EvaluationOutcome.Result.BREACH, matched.getResult(), matched.getValueJson());
        JsonNode details = Json.mapper().readTree(matched.getValueJson());
        assertEquals(1, details.path("count").asLong(), matched.getValueJson());
        assertEquals(1, details.path("matches").size(), matched.getValueJson());
        assertEquals("BETA under the saved rule", details.path("matches").get(0).path("message").asText());
    }

    @Test
    void aDelayedFirstFlushPreservesTheExactSaveAndItsMatches() throws Exception {
        counting();
        Monitor monitor = database.logMonitor("errors", "{\"pattern\":\"ALPHA\",\"includeMatches\":true}");
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(120);
        Instant savedAt = start.plusSeconds(1).plusNanos(234_567_000);
        monitor.setUpdatedTime(savedAt);
        MonitorRepository.updateMonitor(monitor);

        LogPipeline delayed = spy(pipeline);
        doAnswer(call -> {
            matched(Level.ERROR, "x", "ALPHA after the precise save", start.plusSeconds(4).toEpochMilli());
            return call.callRealMethod();
        }).when(delayed).coveredThrough(any());
        AtomicInteger calls = new AtomicInteger();
        LogMatchFlushJob.flush(delayed, "node-a",
                () -> start.plusSeconds(calls.getAndIncrement() < 2 ? 2 : 5));
        flushAt(start.plusSeconds(32));

        List<MatchSample> samples = MatchSampleRepository.listCountRows(monitor.getId(), start, start.plusSeconds(35));
        assertEquals(start.plusSeconds(4), samples.get(0).sampleTime());
        assertEquals(savedAt, samples.get(0).coverageTime());
        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(MonitorRepository.getMonitor(monitor.getId()),
                start.plusSeconds(35));
        assertEquals(EvaluationOutcome.Result.BREACH, outcome.getResult(), outcome.getValueJson());
        assertEquals("ALPHA after the precise save",
                Json.mapper().readTree(outcome.getValueJson()).path("matches").get(0).path("message").asText());
    }

    /**
     * A run straight after the one that loaded a saved definition, inside the
     * same second (Quartz runs a late job again at once), writes its row at
     * the save rather than a second before the run, so the evaluator, which
     * leaves out rows from before the save, still reads the line logged since.
     */
    @Test
    void aRowWrittenWithinASecondOfTheSaveIsStampedAtTheSave() throws Exception {
        counting();
        Monitor monitor = database.logMonitor("errors", "{\"threshold\": 1}");
        Instant t = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(120);
        Instant saved = t.plusMillis(10_400);
        monitor.setUpdatedTime(saved);
        MonitorRepository.updateMonitor(monitor);
        flushAt(saved.plusMillis(100)); // loads the saved definition
        matched(Level.ERROR, "x", "logged after the save", saved.plusMillis(300).toEpochMilli());
        flushAt(saved.plusMillis(600)); // the run straight after
        flushAt(saved.plusSeconds(30));
        flushAt(saved.plusSeconds(60));

        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(MonitorRepository.getMonitor(monitor.getId()),
                saved.plusSeconds(60));
        assertEquals(1, Json.mapper().readTree(outcome.getValueJson()).path("count").asLong(), outcome.getValueJson());
        assertEquals(EvaluationOutcome.Result.BREACH, outcome.getResult());
        assertEquals(List.of(saved, saved), rows(monitor).stream().limit(2).map(MatchSample::sampleTime).toList(),
                "a second before either run is before the save");
    }

    @Test
    void savingAMonitorStartsItsCountAfreshSoLinesMatchedByTheOldRuleNeverCount() throws Exception {
        counting();
        Monitor monitor = database.logMonitor("alpha", "{\"pattern\": \"ALPHA\", \"includeMatches\": true}");
        Instant t = Instant.now().minusSeconds(60);
        flushAt(t);
        matched(Level.ERROR, "x", "ALPHA only", t.plusSeconds(5).toEpochMilli());
        flushAt(t.plusSeconds(10));
        matched(Level.ERROR, "x", "ALPHA only, not written yet", t.plusSeconds(11).toEpochMilli());
        assertEquals(EvaluationOutcome.Result.BREACH,
                LogEventsEvaluator.evaluate(monitor, t.plusSeconds(10)).getResult(), "the old rule breaches");

        monitor.setConfigJson("{\"pattern\": \"BETA\", \"includeMatches\": true}");
        monitor.setUpdatedTime(t.plusSeconds(12));
        MonitorRepository.updateMonitor(monitor);
        flushAt(t.plusSeconds(20));

        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, t.plusSeconds(20));
        assertNotEquals(EvaluationOutcome.Result.BREACH, outcome.getResult(), outcome.getValueJson());
        assertEquals(0, Json.mapper().readTree(outcome.getValueJson()).path("count").asLong());
        assertFalse(outcome.getValueJson().contains("ALPHA"), outcome.getValueJson());
        assertEquals(List.of(0L, 1L, 0L), counts(rows(monitor)), "the line matched before the save is not written");
    }

    @Test
    void enablingAMonitorAgainStartsItsCountAfreshAndAMonitorLeftEnabledKeepsItsRows() throws Exception {
        counting();
        Monitor toggled = database.logMonitor("toggled", "{}");
        Monitor steady = database.logMonitor("steady", "{}");
        // The flushes before the enable play out in the last minute, so its stamp comes after them.
        Instant t = Instant.now().minusSeconds(60);
        flushAt(t);
        matched(Level.ERROR, "x", "matched before the disable", t.plusSeconds(5).toEpochMilli());
        flushAt(t.plusSeconds(10));
        try (MockedStatic<SentinelAuditLog> audit = mockStatic(SentinelAuditLog.class)) {
            MonitorService.setEnabled(toggled.getId(), false, 1);
            flushAt(t.plusSeconds(20));
            MonitorService.setEnabled(toggled.getId(), true, 1);
            MonitorService.setEnabled(steady.getId(), true, 1);
        }
        Instant now = Instant.now().plusSeconds(5);
        flushAt(now);

        EvaluationOutcome afresh = LogEventsEvaluator.evaluate(MonitorRepository.getMonitor(toggled.getId()), now);
        assertNotEquals(EvaluationOutcome.Result.BREACH, afresh.getResult(), afresh.getValueJson());
        assertEquals(0, Json.mapper().readTree(afresh.getValueJson()).path("count").asLong(),
                "the row written before the disable no longer counts");

        EvaluationOutcome kept = LogEventsEvaluator.evaluate(MonitorRepository.getMonitor(steady.getId()), now);
        assertEquals(EvaluationOutcome.Result.BREACH, kept.getResult(), kept.getValueJson());
        assertEquals(1, Json.mapper().readTree(kept.getValueJson()).path("count").asLong(),
                "enabling a monitor that is already enabled changes nothing");
        assertNull(MonitorRepository.getMonitor(steady.getId()).getUpdatedTime());
    }

    @Test
    void aRowWithMoreThan3600SecondsOfMatchesIsWrittenWithoutPerSecondCounts() throws Exception {
        counting();
        Monitor monitor = database.logMonitor("errors", "{}");
        flush();
        // Ahead of now: a line older than what a row already covered counts at that time instead.
        long start = System.currentTimeMillis() + 60_000L;
        for (int second = 0; second < 3_600; second++) {
            matched(Level.ERROR, "x", "at the cap", start + second * 1_000L);
        }
        flush();
        for (int second = 0; second <= 3_600; second++) {
            matched(Level.ERROR, "x", "over the cap", start + second * 1_000L);
        }
        flush();
        assertEquals(List.of(0L, 3_600L, 3_601L), counts(rows(monitor)));
        List<String> stored = new ArrayList<>();
        try (Connection connection = database.connection(); Statement sql = connection.createStatement();
                ResultSet result = sql.executeQuery("SELECT second_counts FROM sentinel_match_sample WHERE monitor_id = "
                        + monitor.getId() + " ORDER BY sample_time, id")) {
            while (result.next()) {
                stored.add(result.getString(1));
            }
        }
        assertEquals(List.of(MatchSample.DEFINITION, "until"), fieldNames(stored.get(0)), "nothing matched, and the first row is incomplete");
        assertEquals(3_601, Json.mapper().readTree(stored.get(1)).size());
        assertEquals(List.of(MatchSample.DEFINITION, "until"), fieldNames(stored.get(2)),
                "past the cap only the total is kept, and when its flush drained");
    }

    @Test
    void aLineOlderThanTheWindowDoesNotCountThoughItsRowWasWrittenInsideIt() throws Exception {
        database.collectorIntervalSeconds(60);
        database.setting("evaluator.interval.seconds", 30);
        counting();
        Monitor monitor = database.logMonitor("errors", "{\"windowSeconds\": 30, \"includeMatches\": true}");
        Instant t = Instant.now().minusSeconds(120);
        flushAt(t);
        matched(Level.ERROR, "x", "logged a minute ago", t.plusSeconds(2).toEpochMilli());
        flushAt(t.plusSeconds(62));

        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, t.plusSeconds(62));
        assertNotEquals(EvaluationOutcome.Result.BREACH, outcome.getResult(), outcome.getValueJson());
        JsonNode value = Json.mapper().readTree(outcome.getValueJson());
        assertEquals(30, value.path("windowSeconds").asInt());
        assertEquals(0, value.path("count").asLong());
        assertFalse(outcome.getValueJson().contains("a minute ago"), outcome.getValueJson());

        matched(Level.ERROR, "x", "logged just now", t.plusSeconds(63).toEpochMilli());
        flushAt(t.plusSeconds(66));
        outcome = LogEventsEvaluator.evaluate(monitor, t.plusSeconds(66));
        assertEquals(EvaluationOutcome.Result.BREACH, outcome.getResult(), outcome.getValueJson());
        assertEquals(1, Json.mapper().readTree(outcome.getValueJson()).path("count").asLong());
        assertTrue(outcome.getValueJson().contains("logged just now"), outcome.getValueJson());
        assertFalse(outcome.getValueJson().contains("a minute ago"), outcome.getValueJson());
    }

    @Test
    void aRowWrittenLateAfterAFailedWriteCountsOnlyItsLinesInsideTheWindow() throws Exception {
        counting();
        Monitor monitor = database.logMonitor("errors",
                "{\"windowSeconds\": 60, \"threshold\": 2, \"includeMatches\": true}");
        Instant t = Instant.now().minusSeconds(300);
        flushAt(t);
        matched(Level.ERROR, "x", "logged before the window", t.plusSeconds(2).toEpochMilli());
        sql("RENAME TABLE sentinel_match_sample TO sentinel_match_sample_away");
        try {
            flushAt(t.plusSeconds(30));
        } finally {
            sql("RENAME TABLE sentinel_match_sample_away TO sentinel_match_sample");
        }
        matched(Level.ERROR, "x", "logged inside the window", t.plusSeconds(125).toEpochMilli());
        flushAt(t.plusSeconds(130));
        assertEquals(List.of(0L, 2L), counts(rows(monitor)), "one late row holds both lines");

        EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, t.plusSeconds(130));
        assertNotEquals(EvaluationOutcome.Result.BREACH, outcome.getResult(), outcome.getValueJson());
        assertEquals(1, Json.mapper().readTree(outcome.getValueJson()).path("count").asLong());
        assertFalse(outcome.getValueJson().contains("before the window"), outcome.getValueJson());
    }

    @ParameterizedTest
    @CsvSource({"AT_LEAST, 250, 240, BREACH, false, false", "AT_LEAST, 175, 240, BREACH, true, false",
            "AT_LEAST, 175, 240, BREACH, true, true", "AT_MOST, 250, 250, OK, false, false"})
    void aDelayedFlushFindsCountsAndMatchesAfterAnotherWriterAdvancesTheCursor(String condition, int eventSecond,
            int previousEnd, EvaluationOutcome.Result expected, boolean historical, boolean coverageBeforeRetention)
            throws Exception {
        counting();
        Monitor monitor = database.logMonitor("errors", "{\"condition\":\"" + condition
                + "\",\"windowSeconds\":60,\"threshold\":" + ("AT_MOST".equals(condition) ? 0 : 1)
                + ",\"includeMatches\":true}");
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(600);
        Instant coverageStart = coverageBeforeRetention ? start.minusSeconds(86_400) : start;
        flushAt(coverageStart.plusSeconds(1));
        reportThrough(monitor, start, 0, 240);
        if (previousEnd > 240) {
            reportThrough(monitor, start, previousEnd, previousEnd);
        }
        TriggerState prior = new TriggerState();
        SentinelSettings settings = new SentinelSettings();
        settings.setSampleRetentionDays(1);
        EvaluationOutcome baseline = LogEventsEvaluator.evaluate(monitor, start.plusSeconds(previousEnd + 5), settings);
        prior.setLastValueJson(baseline.getValueJson());
        assertEquals(start.plusSeconds(previousEnd).toString(),
                Json.mapper().readTree(baseline.getValueJson()).path("judgedThrough").asText());

        Instant began = coverageStart.plusSeconds(31);
        Instant resumed = start.plusSeconds(270);
        AtomicReference<Instant> clock = new AtomicReference<>(began);
        LogMatchFlushJob.flush(pipeline, "node-a", () -> {
            if (clock.compareAndSet(began, resumed)) {
                return began;
            }
            if (clock.compareAndSet(resumed, resumed.plusMillis(1))) {
                matched(Level.ERROR, "x", "matched while the flush was stalled",
                        start.plusSeconds(eventSecond).toEpochMilli());
                if (historical) {
                    matched(Level.ERROR, "x", "another historical match", start.plusSeconds(eventSecond).toEpochMilli());
                    matched(Level.ERROR, "x", "a newer match from the same flush", start.plusSeconds(260).toEpochMilli());
                }
            }
            return clock.get();
        });
        Instant indexed = start.plusSeconds(historical ? 260 : eventSecond);
        List<MatchSample> delayed = MatchSampleRepository.listCountRows(monitor.getId(), indexed, indexed).stream()
                .filter(row -> row.nodeId().equals("node-a")).toList();
        assertEquals(1, delayed.size());
        assertEquals(coverageStart.plusSeconds(30), delayed.get(0).coverageTime());
        if (!coverageBeforeRetention) {
            flushAt(start.plusSeconds(301));
        }
        reportThrough(monitor, start, 270, 300);

        EvaluationOutcome evaluated = LogEventsEvaluator.evaluate(monitor, start.plusSeconds(305), settings, prior);
        assertEquals(expected, evaluated.getResult(), evaluated.getValueJson());
        JsonNode details = Json.mapper().readTree(evaluated.getValueJson());
        assertEquals(historical ? 2 : 1, details.path("count").asLong());
        assertEquals(historical, details.path("lateBreach").asBoolean());
        assertEquals(1, details.path("spanCount").asLong());
        assertEquals(historical ? 2 : 1, details.path("matches").size(), evaluated.getValueJson());
        assertEquals("matched while the flush was stalled", details.path("matches").get(0).path("message").asText());
        prior.setLastValueJson(evaluated.getValueJson());

        EvaluationOutcome retry = LogEventsEvaluator.evaluate(monitor, start.plusSeconds(305), settings, prior);
        assertTrue(LogEventsEvaluator.judgedNothing(retry), retry.getValueJson());
        if (!coverageBeforeRetention) {
            flushAt(start.plusSeconds(311));
        }
        reportThrough(monitor, start, 310, 310);
        EvaluationOutcome overlap = LogEventsEvaluator.evaluate(monitor, start.plusSeconds(311), settings, prior);
        JsonNode next = Json.mapper().readTree(overlap.getValueJson());
        assertEquals(1, next.path("count").asLong());
        assertEquals(0, next.path("spanCount").asLong(), "the next window can overlap without covering the match twice");
    }

    @ParameterizedTest
    @CsvSource({"271", "315"})
    void anIndexAfterTheTickDoesNotHideAnOlderHeartbeat(int newestMatch) throws Exception {
        counting();
        Monitor monitor = database.logMonitor("heartbeat",
                "{\"condition\":\"AT_MOST\",\"threshold\":0,\"windowSeconds\":60}");
        // A future fixed tick keeps the +315 index beyond the old tick-plus-30-second bound.
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(600);
        for (String node : List.of("node-a", "node-b")) {
            assertTrue(NodeLeaseRepository.refreshNodePresence("sentinel-presence-" + node, node, 90, Map.of(),
                    () -> true));
        }
        flushAt(start.plusSeconds(61));
        reportThrough(monitor, start, 0, 240);
        TriggerState prior = new TriggerState();
        prior.setLastValueJson(LogEventsEvaluator.evaluate(monitor, start.plusSeconds(245)).getValueJson());

        Instant indexed = start.plusSeconds(newestMatch);
        AtomicInteger clockReads = new AtomicInteger();
        LogMatchFlushJob.flush(pipeline, "node-a", () -> {
            int read = clockReads.getAndIncrement();
            if (read == 0) {
                return start.plusSeconds(131);
            }
            if (read == 1) {
                matched(Level.ERROR, "x", "heartbeat in the window", start.plusSeconds(240).toEpochMilli());
                matched(Level.ERROR, "x", "heartbeat after the tick", indexed.toEpochMilli());
            }
            return indexed;
        });
        String lease = "sentinel-presence-node-a";
        assertTrue(NodeLeaseRepository.releaseNodeLease(lease, "node-a",
                NodeLeaseRepository.getNodeLease(lease).getLeaseEpoch()));
        reportThrough(monitor, start, 270, 270);
        MatchSampleRepository.insertSamples(List.of(new MatchSample(null, "node-b", monitor.getId(), null,
                start.plusSeconds(272), 2, null, true,
                "{\"" + start.plusSeconds(240).getEpochSecond() + "\":2}")));

        Instant tick = start.plusSeconds(270);
        EvaluationOutcome evaluated = LogEventsEvaluator.evaluate(monitor, tick, new SentinelSettings(), prior);
        assertEquals(EvaluationOutcome.Result.OK, evaluated.getResult(), evaluated.getValueJson());
        JsonNode details = Json.mapper().readTree(evaluated.getValueJson());
        assertEquals(1, details.path("count").asLong(), evaluated.getValueJson());
        assertEquals(1, details.path("perNode").path("node-a").asLong(), evaluated.getValueJson());
        assertEquals(0, details.path("perNode").path("node-b").asLong(), evaluated.getValueJson());
        assertEquals(tick.toString(), details.path("judgedThrough").asText(), evaluated.getValueJson());
    }

    private void reportThrough(Monitor monitor, Instant start, int from, int to) {
        List<MatchSample> samples = new ArrayList<>();
        for (int second = from; second <= to; second += 30) {
            samples.add(new MatchSample(null, "node-b", monitor.getId(), null, start.plusSeconds(second), 0, null, true));
        }
        MatchSampleRepository.insertSamples(samples);
    }

    @Test
    void aQueueCapacitySavedOnAnotherNodeIsAppliedHereAtTheNextFlushAndKeepsWhatIsQueued() {
        database.logMonitor("errors", "{}");
        start();
        flush();
        pipeline.matcher().stop(2_000);
        for (int i = 0; i < 3; i++) {
            pipeline.queue().offer(LogQueueTest.event(Level.ERROR, "x", "line " + i));
        }
        assertEquals(1_000, pipeline.queue().capacity());

        // Another node's save writes the stored property; nothing on this node is called.
        database.setting("log.queue.capacity", 2_500);
        flush();
        assertEquals(2_500, pipeline.queue().capacity());
        assertEquals(3, pipeline.queue().depth(), "lines already queued stay");
    }

    @Test
    void aFailedCapacityReadKeepsTheLiveQueueAndStillWritesMatches() throws Exception {
        database.setting("log.queue.capacity", 10_000);
        Monitor monitor = database.logMonitor("errors", "{}");
        counting();
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(60);
        flushAt(now);
        assertEquals(10_000, pipeline.queue().capacity());
        matched(Level.ERROR, "x", "drained during the outage", now.plusSeconds(1).toEpochMilli());
        pipeline.matcher().stop(2_000);
        for (int i = 0; i < 1_050; i++) {
            pipeline.queue().offer(LogQueueTest.event(Level.ERROR, "x", "queued"));
        }
        when(ConfigurationController.getInstance().getProperty(
                SentinelServletInterface.PLUGIN_POINT, "log.queue.capacity")).thenReturn(null);
        try (var connection = database.connection(); var sql = connection.createStatement()) {
            sql.execute("RENAME TABLE CONFIGURATION TO unavailable_settings");
            try {
                flushAt(now.plusSeconds(10));
                pipeline.queue().offer(LogQueueTest.event(Level.ERROR, "x", "arrived during the outage"));
                assertEquals(10_000, pipeline.queue().capacity());
                assertEquals(1_051, pipeline.queue().depth());
                assertEquals(0, pipeline.queue().dropped());
                assertEquals(List.of(0L, 1L), counts(rows(monitor)));
            } finally {
                sql.execute("RENAME TABLE unavailable_settings TO CONFIGURATION");
            }
        }
    }

    @Test
    void anUnchangedQueueCapacitySettingCausesNoResize() {
        start();
        LogPipeline watched = spy(pipeline);
        database.setting("log.queue.capacity", 1_000);
        LogMatchFlushJob.flush(watched, "node-a");
        verify(watched, never()).resize(anyInt());
        assertEquals(1_000, pipeline.queue().capacity());
    }

    @Test
    void aStopWritesTheLinesMatchedSinceTheLastFlushAsARowAndPendingNotifications() {
        Monitor monitor = database.logMonitor("each", EACH_NOTIFICATION);
        start();
        flush();
        Instant first = Instant.parse("2099-11-23T12:00:00.001Z");
        Instant second = Instant.parse("2099-11-23T12:00:04.002Z");
        matched(Level.ERROR, "com.example.Engine", "first after the last flush", first.toEpochMilli());
        matched(Level.ERROR, "com.example.Engine", "second after the last flush", second.toEpochMilli());

        pipeline.stop();

        assertEquals(List.of(0L, 2L), counts(rows(monitor)));
        assertEquals(List.of(false, false), completes(rows(monitor)),
                "lines logged between the detach and the stop's row were not counted");
        List<AlertEvent> written = notifications(monitor);
        assertEquals(List.of(first, second), written.stream().map(AlertEvent::getOpenedTime).sorted().toList());
        assertTrue(written.stream().allMatch(AlertEvent::isProblemPending), "left for the leader's evaluator");
        assertTrue(pipeline.counter().drain().isEmpty(), "the stop still forgets the counts");
    }

    @Test
    void aStopWithNothingMatchedWritesOnlyTheZeroCountRow() {
        Monitor monitor = database.logMonitor("each", EACH_NOTIFICATION);
        start();
        flush();

        pipeline.stop();

        assertEquals(List.of(0L, 0L), counts(rows(monitor)), "the row every flush writes: this node watched");
        assertEquals(List.of(), notifications(monitor));
    }

    @Test
    void aStopBeforeAnyFlushLoadedTheMonitorsWritesNothing() {
        Monitor monitor = database.logMonitor("each", EACH_NOTIFICATION);
        start();
        matched(Level.ERROR, "x", "not counted: no monitor loaded yet", 1L);

        pipeline.stop();

        assertEquals(List.of(), rows(monitor));
        assertEquals(List.of(), notifications(monitor));
    }

    @Test
    void aLineStillQueuedWhenTheMatcherStopsIsMatchedAndWrittenByTheStop() {
        Monitor monitor = database.logMonitor("each", EACH_NOTIFICATION);
        start();
        flush();
        pipeline.matcher().stop(2_000);
        pipeline.queue().offer(LogQueueTest.event(Level.ERROR, "x", "queued, not yet matched"));

        pipeline.stop();

        assertEquals(List.of(0L, 1L), counts(rows(monitor)));
        assertEquals(1, notifications(monitor).size());
        assertEquals(0, pipeline.queue().depth());
    }

    @Test
    void aFailedNotificationWriteAtTheStopStillStopsAndForgetsTheCounts() {
        Monitor monitor = database.logMonitor("each", EACH_NOTIFICATION);
        start();
        flush();
        matched(Level.ERROR, "x", "matched before the stop", 1L);
        refusingNotificationsOf(monitor, () -> assertDoesNotThrow(pipeline::stop));
        assertEquals(List.of(0L), counts(rows(monitor)), "no counts without their notifications");
        assertEquals(List.of(), notifications(monitor));
        assertTrue(pipeline.counter().drain().isEmpty());
        assertFalse(pipeline.matcher().isAlive());
    }

    @Test
    void aFailedMonitorReadAtTheStopStillStopsAndForgetsTheCounts() {
        Monitor monitor = database.logMonitor("each", EACH_NOTIFICATION);
        start();
        flush();
        matched(Level.ERROR, "x", "matched before the stop", 1L);
        try (MockedStatic<MonitorRepository> monitors = mockStatic(MonitorRepository.class)) {
            monitors.when(() -> MonitorRepository.listMonitors(any(), any(), any(), any()))
                    .thenThrow(new LinkageError("database driver gone"));
            assertDoesNotThrow(pipeline::stop);
        }
        assertEquals(List.of(0L), counts(rows(monitor)));
        assertEquals(List.of(), notifications(monitor));
        assertTrue(pipeline.counter().drain().isEmpty());
    }

    @Test
    void aFinalFlushThatDoesNotFinishIsLeftBehindAfterItsTimeLimitAndInterrupted() throws Exception {
        CountDownLatch interrupted = new CountDownLatch(1);
        long started = System.nanoTime();

        LogPipeline.runWithin(() -> {
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                interrupted.countDown();
            }
        }, 300);

        long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(waitedMillis >= 300 && waitedMillis < 3_000, "waited " + waitedMillis + " ms");
        assertTrue(interrupted.await(5, TimeUnit.SECONDS), "the abandoned flush is interrupted");
    }
}
