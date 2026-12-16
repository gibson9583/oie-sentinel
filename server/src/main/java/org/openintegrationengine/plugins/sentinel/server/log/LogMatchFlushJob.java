/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.log;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;
import org.openintegrationengine.plugins.sentinel.server.db.MatchSampleRepository;
import org.openintegrationengine.plugins.sentinel.server.db.MonitorRepository;
import org.openintegrationengine.plugins.sentinel.server.engine.SentinelLeadership;
import org.openintegrationengine.plugins.sentinel.server.engine.SentinelScheduler;
import org.openintegrationengine.plugins.sentinel.server.service.SettingsService;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertEvent;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.MonitorType;
import org.openintegrationengine.plugins.sentinel.shared.model.SentinelSettings;

/**
 * Writes this node's Log monitor counts to {@code sentinel_match_sample}, one
 * row per enabled monitor per run, at the collector interval, and this node's
 * each-occurrence notifications to {@code sentinel_alert_event}. It runs on
 * every node with no leadership check: each node counts its own log, the
 * leader's evaluator sums the nodes, and the leader's outbox pass delivers
 * the notifications.
 *
 * <p>A row, zero counts included, says "this node watched". Its time is where
 * the node's counting has reached, not when it was written: the oldest line
 * still queued or being checked, at most a second before the flush (see
 * {@link LogPipeline#coveredThrough}), so a window never ends after a line
 * that is still waiting. It is marked
 * incomplete when lines may have gone uncounted in its interval (see
 * {@link LogPipeline#takeComplete()}, plus timed-out pattern checks and a
 * detached appender or stuck matcher). After a failed write, everything
 * drained waits in memory for the next run. Notifications are written first:
 * if they fail nothing is written, and if the counts fail only the counts
 * wait. A graceful stop writes once more, through {@link #flushOnStop}, and
 * nothing waits after that.</p>
 *
 * <p>Matched lines are stored as a JSON array, oldest first, of
 * {@code {"time", "node", "level", "logger", "message"}}, {@code time} being
 * ISO-8601 UTC with milliseconds. Each row also stores its count per second
 * of the lines' own time, a JSON object of epoch second to count, so the
 * evaluator can tell which lines fall inside a window even when a row was
 * written late. An incomplete row adds {@code until} there: the moment, in
 * epoch milliseconds, after this run drained and took its completeness, by
 * which any line it lost had been logged. A row without per-second counts
 * adds it too: every line it holds had been matched by then, and a line
 * matched after the run took its time can be newer than the row's time.</p>
 */
@DisallowConcurrentExecution
public class LogMatchFlushJob implements Job {

    private static final Logger log = LoggerFactory.getLogger(LogMatchFlushJob.class);

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC);

    /** Why the previous run wrote nothing, so the warning comes once per change. */
    private static volatile String lastNotCounting;

    /** Never throws: Quartz would only log it, and the schedule must keep firing. */
    @Override
    public void execute(JobExecutionContext context) {
        try {
            flush(LogPipeline.get(), SentinelLeadership.nodeId());
        } catch (Throwable t) {
            log.error("Log events flush failed", t);
        }
    }

    static void flush(LogPipeline pipeline, String nodeId) {
        flush(pipeline, nodeId, Instant::now);
    }

    /** @param clock when the flush happens, for tests that play time out */
    static void flush(LogPipeline pipeline, String nodeId, Supplier<Instant> clock) {
        // Take a conservative coverage time before reading the database.
        // Counters and rows use the monitor definitions returned by the read.
        Instant now = clock.get();
        try {
            if (LogEventAppender.ensureAttached()) {
                pipeline.markIncomplete();
                log.warn("Sentinel's log appender was missing from the engine's log4j configuration, probably after "
                        + "a reconfiguration, and has been put back. Lines logged in between were not counted.");
            }
        } catch (Exception e) {
            log.warn("Could not check Sentinel's log appender", e);
        }

        List<Monitor> monitors;
        try {
            monitors = MonitorRepository.listMonitors(null, MonitorType.LOG_EVENTS, Boolean.TRUE, null);
        } catch (Exception e) {
            log.warn("Could not read Log monitors; counting goes on with the previous ones and this flush writes "
                    + "nothing", e);
            reportProblems(pipeline, nodeId);
            return;
        }
        // Read again after the listing: a save the listing saw happened before now.
        pipeline.refresh(monitors, clock.get().toEpochMilli());
        // A save resizes and reschedules only the node that served it; every node
        // applies the stored queue capacity and collector interval here.
        SentinelSettings settings = null;
        try {
            settings = SettingsService.readLogFlushSettings();
        } catch (RuntimeException unavailable) {
            log.warn("Could not read Sentinel's Log flush settings; using the live queue capacity and cadence",
                    unavailable);
        }
        if (settings != null) {
            int capacity = settings.getLogQueueCapacity();
            if (capacity != pipeline.queue().capacity()) {
                pipeline.resize(capacity);
            }
            // Read again under the scheduler's lock, so a save in between isn't undone.
            SentinelScheduler.getInstance().followLogFlushInterval(
                    () -> SettingsService.readLogFlushSettings().getCollectorIntervalSeconds());
        }

        String notCounting = pipeline.notCountingReason();
        if (!Objects.equals(notCounting, lastNotCounting)) {
            lastNotCounting = notCounting;
            if (notCounting != null) {
                log.warn("Node {} marks its Log monitor counts incomplete until this clears: {}", nodeId, notCounting);
            }
        }
        // Taken after the drain: a loss recorded any later is of a line still
        // queued or being checked then, so no older than this row's time, and
        // the next row's interval holds it.
        write(pipeline, monitors, nodeId, () -> {
            reportProblems(pipeline, nodeId);
            return pipeline.takeComplete() && pipeline.notCountingReason() == null;
        }, false, now, clock);
    }

    /**
     * The last flush, from a graceful stop once the appender is detached and
     * the matcher stopped: what was matched since the previous flush goes
     * through the same write as every run, and its notifications stay pending
     * for the leader's evaluator. Nothing here puts the appender back. The
     * rows are incomplete, because lines logged between the detach and the
     * row's time were not counted.
     */
    static void flushOnStop(LogPipeline pipeline, String nodeId) {
        Instant now = Instant.now();
        List<Monitor> monitors;
        try {
            monitors = MonitorRepository.listMonitors(null, MonitorType.LOG_EVENTS, Boolean.TRUE, null);
        } catch (Exception e) {
            log.warn("Could not read Log monitors at the stop; the lines matched since the last flush are not written",
                    e);
            return;
        }
        pipeline.refresh(monitors, Instant.now().toEpochMilli());
        reportProblems(pipeline, nodeId);
        write(pipeline, monitors, nodeId, () -> false, true, now, Instant::now);
    }

    /**
     * A monitor's row time: where counting has reached, but never before the
     * save of the definition it counts. The evaluator starts its read at
     * the save, and the counter counts no line logged before it, so a
     * row written within a second of the save (the next run straight after
     * an overrun) would otherwise hide lines logged since.
     */
    static Instant stamp(Instant covered, Monitor monitor) {
        Instant saved = monitor == null ? null : monitor.getUpdatedTime();
        return saved != null && saved.isAfter(covered) ? saved : covered;
    }

    private static void write(LogPipeline pipeline, List<Monitor> monitors, String nodeId,
            BooleanSupplier takeComplete, boolean stopping, Instant now, Supplier<Instant> clock) {
        LogMatchCounter counter = pipeline.counter();
        // Before the drain: what isn't drained now is still pending, so no older than this.
        Instant covered = pipeline.coveredThrough(now);
        Map<Integer, LogMatchCounter.Drained> drained = counter.drain();
        boolean complete = takeComplete.getAsBoolean();
        // After the drain and the completeness: a line this run lost (dropped,
        // timed out, not checked after an internal error, missed while the
        // appender was away, or before a new definition was loaded) was logged
        // after the node's previous row and no later than this.
        long until = clock.get().toEpochMilli();
        if (drained.isEmpty()) {
            return;
        }
        List<MatchSample> samples = new ArrayList<>(drained.size());
        List<AlertEvent> notifications = new ArrayList<>();
        Map<Integer, Monitor> byId = new HashMap<>();
        monitors.forEach(monitor -> byId.put(monitor.getId(), monitor));
        for (Map.Entry<Integer, LogMatchCounter.Drained> entry : drained.entrySet()) {
            LogMatchCounter.Drained value = entry.getValue();
            Monitor monitor = byId.get(entry.getKey());
            Instant stamp = stamp(covered, monitor);
            // A matcher backlog holds the row's time back; when it does, the row says when it was written,
            // so the node still counts as writing.
            Long written = stamp.toEpochMilli() < now.toEpochMilli() - LogPipeline.APPENDER_MARGIN_MILLIS
                    ? now.toEpochMilli() : null;
            // The drain's moment, for an incomplete row and for one without per-second counts.
            Long drainedAt = complete && value.complete() && value.seconds() != null ? null : until;
            // A long flush can drain matches well ahead of its original timestamp. Index
            // the row by its latest counted second so lookback reads still find those lines.
            // The original timestamp remains the coverage boundary.
            Instant lookup = stamp;
            if (value.seconds() != null && !value.seconds().isEmpty()) {
                long latest = Math.min(value.seconds().lastKey(), Math.floorDiv(until, 1000L));
                if (latest > stamp.plusMillis(LogPipeline.APPENDER_MARGIN_MILLIS).getEpochSecond()) {
                    lookup = Instant.ofEpochSecond(latest);
                }
            }
            Instant coveredThrough = lookup.equals(stamp) ? null : stamp;
            String definition = monitor == null ? null : LogEventsConfig.definitionKey(monitor);
            samples.add(new MatchSample(null, nodeId, entry.getKey(), null, lookup, value.count(),
                    value.samples().isEmpty() ? null : samplesJson(value.samples(), nodeId),
                    complete && value.complete(),
                    secondCountsJson(value.seconds(), drainedAt, written, coveredThrough, definition), coveredThrough,
                    definition));
            LogEventsConfig config = monitor == null ? null
                    : LogEventsConfig.lenient(monitor.getId(), monitor.getConfigJson());
            if (config != null && config.notifiesEachOccurrence()) {
                notifications.addAll(LogNotifications.forOccurrences(monitor, config, value, nodeId, now));
            }
        }
        // The drain consumed the pipeline's completeness, so what a failed write
        // puts back carries each row's own: the retried row is no more complete.
        Map<Integer, LogMatchCounter.Drained> back = new HashMap<>();
        drained.forEach((id, value) -> back.put(id, value.withComplete(complete && value.complete())));
        try {
            LogNotifications.insert(notifications);
        } catch (Exception e) {
            if (stopping) {
                log.error("Failed to write {} Log notification(s) at the stop; they and this flush's counts are lost",
                        notifications.size(), e);
                return;
            }
            counter.recredit(back);
            log.error("Failed to write {} Log notification(s); they and this flush's counts are kept for the next "
                    + "flush", notifications.size(), e);
            return;
        }
        try {
            MatchSampleRepository.insertSamples(samples);
        } catch (Exception e) {
            if (stopping) {
                log.error("Failed to write {} log match sample(s) at the stop; their counts are lost", samples.size(),
                        e);
                return;
            }
            Map<Integer, LogMatchCounter.Drained> counts = new HashMap<>();
            back.forEach((id, value) -> counts.put(id, value.countsOnly()));
            counter.recredit(counts);
            log.error("Failed to write {} log match sample(s); their counts are kept for the next flush",
                    samples.size(), e);
        }
    }

    /**
     * @return {@code {"epochSecond": count, ...}} in second order, or
     *         {@code null} when nothing matched or the tally kept no per-second
     *         counts (more than {@link LogMatchCounter#MAX_SECONDS} seconds)
     */
    static String secondCountsJson(SortedMap<Long, Long> seconds) {
        return secondCountsJson(seconds, null, null);
    }

    /**
     * The row's count per second, and for an incomplete row, {@code until}:
     * the latest moment, in epoch milliseconds, a line its count is missing
     * could have been logged. Lost lines may be newer than the row's time,
     * which is only where counting had reached. A row without per-second
     * counts keeps {@code until} too: every line it holds had been matched by
     * then. And {@code written}, when a
     * matcher backlog held the row's time back more than the appender margin
     * behind its write: when it was written, in epoch milliseconds.
     */
    static String secondCountsJson(SortedMap<Long, Long> seconds, Long until, Long written) {
        return secondCountsJson(seconds, until, written, null, null);
    }

    private static String secondCountsJson(SortedMap<Long, Long> seconds, Long until, Long written,
            Instant coveredThrough, String definition) {
        if ((seconds == null || seconds.isEmpty()) && until == null && written == null && definition == null) {
            return null;
        }
        ObjectNode counts = Json.mapper().createObjectNode();
        // Keep metadata first so the repository can read it without traversing the counts.
        if (definition != null) {
            counts.put(MatchSample.DEFINITION, definition);
        }
        if (coveredThrough != null) {
            counts.put(MatchSample.COVERED_THROUGH, coveredThrough.toString());
        }
        if (seconds != null) {
            seconds.forEach((second, count) -> counts.put(String.valueOf(second), count));
        }
        if (until != null) {
            counts.put(UNTIL, until);
        }
        if (written != null) {
            counts.put(WRITTEN, written);
        }
        return Json.write(counts);
    }

    /** The key of the drain's moment among the per-second counts of an incomplete row or one without them. */
    public static final String UNTIL = "until";

    /** The key of a backlogged row's write time among its per-second counts. */
    public static final String WRITTEN = "written";

    static String samplesJson(List<LogMatchCounter.MatchedLine> lines, String nodeId) {
        return Json.write(toJson(lines, nodeId));
    }

    static ArrayNode toJson(List<LogMatchCounter.MatchedLine> lines, String nodeId) {
        ArrayNode array = Json.mapper().createArrayNode();
        for (LogMatchCounter.MatchedLine line : lines) {
            ObjectNode node = array.addObject();
            node.put("time", TIME.format(Instant.ofEpochMilli(line.timeMillis())));
            node.put("node", nodeId);
            node.put("level", line.level());
            node.put("logger", line.logger());
            node.put("message", line.message());
        }
        return array;
    }

    private static void reportProblems(LogPipeline pipeline, String nodeId) {
        Map<Integer, Long> timedOut = pipeline.counter().drainTimedOut();
        long internalErrors = pipeline.counter().drainInternalErrors() + pipeline.queue().drainInternalErrors();
        if (internalErrors > 0) {
            pipeline.markIncomplete();
        }
        if (timedOut.isEmpty() && internalErrors == 0) {
            return;
        }
        log.warn("Log events on node {} since the last flush: pattern checks stopped at the {} ms limit, by monitor "
                        + "id: {}; {} log line(s) not checked because of an internal error", nodeId,
                LogMatcher.TIME_LIMIT_NANOS / 1_000_000, timedOut, internalErrors);
    }
}
