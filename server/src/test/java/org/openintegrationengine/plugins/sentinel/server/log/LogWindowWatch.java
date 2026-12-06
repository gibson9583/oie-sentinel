/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.log;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.MonitorType;
import org.openintegrationengine.plugins.sentinel.shared.model.ScopeType;
import org.openintegrationengine.plugins.sentinel.shared.model.Severity;
import org.openintegrationengine.plugins.sentinel.shared.model.TriggerState;

/**
 * One monitor of a {@link LogWindowScenario}, which can hold several sharing
 * one pipeline: its definition, its truth and the test's checks of it.
 */
final class LogWindowWatch {

    final Monitor monitor = new Monitor();
    final boolean atMost;
    final int threshold;
    final long windowSeconds;
    /** Whether its pattern runs out of time on the scenario's slow line. */
    final boolean timesOut;
    final LogWindowLedger ledger = new LogWindowLedger();
    final LogWindowScenario.Checks checks;
    /** Ledger indexes counted since the last row written. */
    final List<Integer> countedSinceFlush = new ArrayList<>();
    /** The {@code from} of every row read by the evaluation running now. */
    final List<Instant> reads = new ArrayList<>();
    boolean savedSinceRefresh;
    boolean counting;
    long countsFrom;
    TriggerState prior;
    /** Bytes the latest evaluation allocated on its thread. */
    long allocated;

    LogWindowWatch(int id, boolean atMost, int threshold, long windowSeconds, String pattern, boolean timesOut,
            long saved, LogWindowScenario.Checks checks) {
        this.atMost = atMost;
        this.threshold = threshold;
        this.windowSeconds = windowSeconds;
        this.timesOut = timesOut;
        this.checks = checks;
        monitor.setId(id);
        monitor.setName("simulated " + id);
        monitor.setMonitorType(MonitorType.LOG_EVENTS);
        monitor.setScopeType(ScopeType.ALL);
        monitor.setSeverity(Severity.HIGH);
        monitor.setEnabled(true);
        monitor.setUpdatedTime(Instant.ofEpochMilli(saved));
        monitor.setConfigJson("{\"condition\":\"" + (atMost ? "AT_MOST" : "AT_LEAST") + "\",\"threshold\":"
                + threshold + ",\"windowSeconds\":" + windowSeconds
                + (pattern == null ? "" : ",\"pattern\":\"" + pattern + "\"") + "}");
    }

    /** A row the flush wrote for this monitor: checked against what was counted, then kept. */
    void wrote(LogWindowScenario s, MatchSample sample) {
        TreeMap<Long, Long> expected = new TreeMap<>();
        for (int line : countedSinceFlush) {
            expected.merge(Math.floorDiv(ledger.lines.get(line)[2], 1000L), 1L, Long::sum);
        }
        assertEquals(countedSinceFlush.size(), sample.matchCount(), s.description);
        TreeMap<Long, Long> seconds = LogWindowLedger.seconds(sample);
        if (expected.size() > LogMatchCounter.MAX_SECONDS) {
            assertTrue(seconds.isEmpty(), s.description + ": too many seconds to keep");
            s.features.add("too many seconds written");
        } else {
            assertEquals(expected, seconds, s.description + ": per-second counts");
        }
        boolean legacy = (seconds.isEmpty() && sample.matchCount() > 0)
                || sample.sampleTime().toEpochMilli() < s.upgradeAt;
        MatchSample stored = sample.sampleTime().toEpochMilli() < s.upgradeAt
                ? new MatchSample(sample.id(), sample.nodeId(), sample.monitorId(), sample.channelId(),
                        sample.sampleTime(), sample.matchCount(), sample.samplesJson(), sample.complete(), null)
                : sample;
        long stamp = sample.sampleTime().toEpochMilli();
        long writtenAt = stored.secondCounts() == null || stamp >= s.now - LogWindowScenario.MARGIN ? stamp : s.now;
        ledger.wrote(new LogWindowLedger.Row(stored, s.now + s.writeDelay, new ArrayList<>(countedSinceFlush), legacy,
                writtenAt));
        countedSinceFlush.clear();
    }

    /** The rows the repository returns to this monitor's evaluation. */
    List<MatchSample> visibleRows(Instant from, Instant to, long now) {
        reads.add(from);
        return ledger.visibleRows(from, to, now);
    }

    /** The definition was saved now: the next refresh replaces its tally. */
    void save(long now) {
        monitor.setUpdatedTime(Instant.ofEpochMilli(now));
        savedSinceRefresh = true;
        ledger.saves.add(now);
    }

    /** What the database keeps across a restart: the stored trigger state only. */
    void restart() {
        if (prior != null) {
            TriggerState stored = new TriggerState();
            stored.setMonitorId(prior.getMonitorId());
            stored.setLastValueJson(prior.getLastValueJson());
            stored.setLastEvaluatedTime(prior.getLastEvaluatedTime());
            prior = stored;
        }
    }
}
