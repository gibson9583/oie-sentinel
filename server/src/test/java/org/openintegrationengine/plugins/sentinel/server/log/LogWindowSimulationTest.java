/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.log;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import com.fasterxml.jackson.databind.JsonNode;

import org.openintegrationengine.plugins.sentinel.server.db.MatchSampleRepository;
import org.openintegrationengine.plugins.sentinel.server.db.MonitorRepository;
import org.openintegrationengine.plugins.sentinel.server.db.NodeLeaseRepository;
import org.openintegrationengine.plugins.sentinel.server.evaluate.EvaluationOutcome;
import org.openintegrationengine.plugins.sentinel.server.evaluate.LogEventsEvaluator;
import org.openintegrationengine.plugins.sentinel.server.service.SettingsService;
import org.openintegrationengine.plugins.sentinel.shared.model.MonitorType;

/**
 * A seeded random simulation of one node counting matched lines and the
 * evaluator judging its windows, through the real queue, matcher, counter,
 * flush and evaluator; only the database is a list in memory. The cases are
 * played out by {@link LogWindowScenario}: a collector interval, an evaluator
 * interval and a window, unequal and not dividing each other (the three the
 * review named come first), lines at random times, matcher delays, flushes
 * that run while a line is queued or being checked, and rows written up to
 * two collector intervals late. Some cases also have lines that reach the
 * queue up to 0.9 seconds after their time (and a few more than the
 * one-second margin late), interval changes, saves, a disable and enable,
 * failed row writes whose counts wait for the next flush, back-to-back
 * flushes, an evaluator pause, an engine crash and restart whose first flush
 * comes a while later, rows written before an upgrade without per-second
 * counts, a queue of one or two lines behind a slow matcher, so lines are
 * dropped while a flush finds others waiting, a pattern that runs past the
 * time limit on some lines, a filter that fails on some, the appender going
 * missing until the next flush puts it back, and two long cases whose failed
 * writes pile up more seconds than a row keeps.
 *
 * <p>This test keeps its own account of which windows are new: the newest
 * second covered is the newest visible row since the save, if it is within
 * two collector intervals of now, and every window ending after the last end
 * this account judged, up to that second, is new. For every evaluation it
 * checks:</p>
 *
 * <ol>
 *   <li>it judges nothing exactly when this account has nothing new, and
 *       otherwise exactly the windows this account has new, none of them
 *       judged before;</li>
 *   <li>it reads rows from no further back than a window and two allowances
 *       before the first window it judges;</li>
 *   <li>its count is the written lines in the window it reports, one of those
 *       judged, the lines of a row without per-second counts only where the
 *       window holds the row's whole span, and every one of them counted
 *       inside it; and its span count every written line newly covered, a
 *       row without per-second counts adding all of its lines when its own
 *       second is newly covered;</li>
 *   <li>"at most N" true only when the lines logged in the deciding window,
 *       lost ones included, number at most N, and none of them was lost; "at
 *       least N" false only when every window judged had fewer than N logged
 *       and lost none: a window counted in full lost no line, whatever lost
 *       it (a full queue, a timed-out check, a failing filter, the appender
 *       missing, a save, a restart);</li>
 *   <li>"at least N" not breached only when no window judged has N written
 *       lines, and "at most N" false only when every one has more than N;</li>
 * </ol>
 * and at the end, that every written line was in a window of an evaluation
 * that ran after its row was written, unless a save came between (for a row
 * without per-second counts, the end of its span was). A line
 * that reaches the queue more than the margin late can't be waited for: it is
 * counted at a later second, once, and left out of the "logged" checks.
 */
class LogWindowSimulationTest {

    private static final long SEED = 20_261_130L;
    private static final int CASES = 300;
    private static final long START = LogWindowScenario.START;

    private LogWindowScenario current;

    @Test
    void everyWrittenLineIsInSomeWindowAndNoWindowReportsLinesMissingThatWereLogged() {
        Random random = new Random(SEED);
        try (MockedStatic<MonitorRepository> monitors = mockStatic(MonitorRepository.class);
                MockedStatic<NodeLeaseRepository> nodes = mockStatic(NodeLeaseRepository.class);
                MockedStatic<SettingsService> settings = mockStatic(SettingsService.class);
                MockedStatic<LogEventAppender> appender = mockStatic(LogEventAppender.class);
                MockedStatic<MatchSampleRepository> samples = mockStatic(MatchSampleRepository.class)) {
            // LogWindowScenario writes every sample as node-a.
            nodes.when(NodeLeaseRepository::listActiveSentinelNodeIds).thenReturn(Set.of("node-a"));
            monitors.when(() -> MonitorRepository.listMonitors(null, MonitorType.LOG_EVENTS, Boolean.TRUE, null))
                    .thenAnswer(call -> current.watches.stream().map(watch -> watch.monitor).toList());
            settings.when(SettingsService::readLogFlushSettings).thenAnswer(call -> current.settings);
            appender.when(LogEventAppender::ensureAttached).thenAnswer(call -> current.putBack());
            samples.when(() -> MatchSampleRepository.insertSamples(any())).thenAnswer(call -> {
                current.written(call.getArgument(0));
                return null;
            });
            samples.when(() -> MatchSampleRepository.listCountRows(anyInt(), any(), any()))
                    .thenAnswer(call -> current.visibleRows(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
            // One pipeline for every case, emptied between them: a spy is slow to make.
            LogWindowInterruptions.CheckHook hook = new LogWindowInterruptions.CheckHook();
            LogPipeline pipeline = spy(new LogPipeline(hook, System::nanoTime));
            doReturn(null).when(pipeline).notCountingReason();
            int evaluations = 0;
            Map<String, Integer> features = new TreeMap<>();
            for (int n = 0; n < CASES + 3; n++) {
                LogWindowScenario.Special special = n < CASES ? LogWindowScenario.Special.NONE
                        : n < CASES + 2 ? LogWindowScenario.Special.TOO_MANY_SECONDS : LogWindowScenario.Special.LONG_WINDOW;
                current = new LogWindowScenario(n, random, pipeline, special, SEED, Judge::new);
                hook.current = current;
                current.reset();
                evaluations += current.run();
                current.features.forEach(feature -> features.merge(feature, 1, Integer::sum));
            }
            assertTrue(evaluations > 5_000, "evaluations: " + evaluations);
            for (String feature : List.of("late", "save", "disable", "failed writes", "back-to-back", "restart",
                    "interval change", "before upgrade", "too many seconds", "too many seconds written", "bursts",
                    "evaluator pause", "dropped", "timed out", "internal error", "appender away",
                    "logged before the first flush after a restart", "nothing new", "several windows",
                    "breach reaching back over the previous end", "two monitors",
                    "one monitor saved while another counted on", "slow line counted by another monitor",
                    "at most breach with complete coverage", "at least OK with complete coverage",
                    "long window", "a row without per-second counts held whole",
                    "a row without per-second counts partly held")) {
                assertTrue(features.getOrDefault(feature, 0) > 0, "no case with " + feature + ": " + features);
            }
        }
    }

    /** The checks for one case. */
    private static final class Judge implements LogWindowScenario.Checks {
        /** Every window judged, by the second it ends. */
        final TreeSet<Long> ends = new TreeSet<>();
        /** Every evaluation that judged something: last judged end, judged through, evaluated at, length. */
        final List<long[]> judged = new ArrayList<>();
        /** This test's last judged end, kept across a restart as the trigger state is. */
        Long lastEnd;

        @Override
        public void evaluated(LogWindowScenario s, LogWindowWatch w, EvaluationOutcome outcome) {
            long now = s.now;
            long saved = w.monitor.getUpdatedTime().toEpochMilli();
            long first = Math.floorDiv(saved, 1000L);
            long allowance = 2L * s.settings.getCollectorIntervalSeconds();
            // A node is reporting while its newest row was written lately; the end is that row's own time.
            LogWindowLedger.Row newest = w.ledger.newestSince(saved, now);
            boolean reporting = newest != null && newest.writtenAt() >= now - allowance * 1000;
            long covered = reporting
                    ? Math.floorDiv(Math.min(newest.sample().coverageTime().toEpochMilli(), now), 1000L) : 0;
            long last = Math.max(lastEnd == null ? first : lastEnd, first);
            boolean nothingNew = !reporting || covered <= last;
            String at = s.description + ", monitor " + w.monitor.getId() + ", evaluation at +" + (now - START) + " ms";
            if (s.longWindow) {
                // A 60-day window over two hours of rows: what judging holds follows the rows. By the window's
                // seconds it would be about 124 MB.
                assertTrue(w.allocated < 48_000_000L, at + ": allocated " + w.allocated + " bytes");
            }
            assertEquals(nothingNew, LogEventsEvaluator.judgedNothing(outcome),
                    at + ": nothing new, by this test's account? " + outcome.getValueJson());
            if (nothingNew) {
                s.features.add("nothing new");
                return;
            }
            JsonNode value = LogWindowLedger.read(outcome.getValueJson());
            long length = value.path("windowSeconds").asLong();
            String context = at + " judging windows ending in (" + (last * 1000 - START) + ", "
                    + (covered * 1000 - START) + "] ms: " + outcome.getResult() + " " + value;
            assertEquals(covered, second(value, "judgedThrough"), context);
            assertEquals(last, second(value, "spanStart"), context);
            assertEquals(covered - last, value.path("windows").asLong(), context);
            for (long end = last + 1; end <= covered; end++) {
                assertTrue(ends.add(end), context + ": the window ending at +" + (end * 1000 - START)
                        + " ms was judged before");
            }
            lastEnd = covered;
            for (Instant from : w.reads) {
                assertTrue(from.getEpochSecond() >= last - length - 2 * allowance - 2,
                        context + ": rows read from " + from);
            }
            if (covered - last > 1) {
                s.features.add("several windows");
            }
            List<long[]> windows = new ArrayList<>();
            for (long end = last + 1; end <= covered; end++) {
                windows.add(new long[] {end - length, end});
            }
            long from = second(value, "windowStart");
            long to = second(value, "windowEnd");
            assertEquals(length, to - from, context);
            assertTrue(to > last && to <= covered, context + ": the deciding window is one judged");
            if (from < last && outcome.getResult() == EvaluationOutcome.Result.BREACH && !w.atMost) {
                s.features.add("breach reaching back over the previous end");
            }
            assertCount(s, w, value.path("count").asLong(), from, to,
                    context + ": the count is the written lines in the deciding window");
            long[] newly = w.ledger.newlyCovered(last, covered, saved, s.now);
            assertEquals(newly[0], value.path("spanCount").asLong(), context + ": every line newly covered. "
                    + w.ledger.visible(s.now, START));
            assertEquals(newly[1], value.path("spanCountWithoutSeconds").asLong(), context + ": those without seconds");
            verdict(s, w, outcome.getResult(), windows, from, to, context);
            judged.add(new long[] {last, covered, now, length});
        }

        /**
         * Holds the verdict to the lines logged and written in the windows
         * judged, each {@code [start, end)} in epoch seconds, and the deciding
         * window {@code [from, to)}.
         */
        static void verdict(LogWindowScenario s, LogWindowWatch w, EvaluationOutcome.Result result,
                List<long[]> windows, long from, long to, String context) {
            LogWindowLedger ledger = w.ledger;
            long saved = w.monitor.getUpdatedTime().toEpochMilli();
            if (w.atMost && result == EvaluationOutcome.Result.BREACH) {
                s.features.add("at most breach with complete coverage");
                assertTrue(ledger.logged(from, to) <= w.threshold,
                        context + ": " + ledger.logged(from, to) + " lines were logged in it");
                // Counted in full: no line in it was lost.
                assertEquals(0, ledger.lost(from, to), context + ": lines lost in it. "
                        + ledger.linesIn(from, to, START) + ". " + ledger.visible(s.now, START));
            }
            boolean reached = false;
            for (long[] window : windows) {
                long all = ledger.written(window[0], window[1], saved, s.now);
                String part = " lines from +" + (window[0] * 1000 - START) + " ms";
                reached |= all >= w.threshold;
                if (!w.atMost && result == EvaluationOutcome.Result.OK) {
                    s.features.add("at least OK with complete coverage");
                    assertEquals(0, ledger.lost(window[0], window[1]), context + ": lines lost" + part + ". "
                            + ledger.linesIn(window[0], window[1], START) + ". " + ledger.visible(s.now, START));
                    long logged = ledger.logged(window[0], window[1]);
                    assertTrue(logged < w.threshold, context + ": " + logged + " logged" + part + ". "
                            + ledger.linesIn(window[0], window[1], START) + ". " + ledger.visible(s.now, START));
                }
                if (w.atMost && result == EvaluationOutcome.Result.OK) {
                    assertTrue(all > w.threshold, context + ": only " + all + " written" + part);
                }
                if (!w.atMost && result != EvaluationOutcome.Result.BREACH) {
                    assertTrue(all < w.threshold, context + ": " + all + " written" + part);
                }
            }
            if (!w.atMost && result == EvaluationOutcome.Result.BREACH) {
                assertTrue(reached, context + ": no window judged holds " + w.threshold + " written lines");
            }
        }

        /**
         * Exactly the written lines, a row without per-second counts counting
         * all of its lines only in a range holding its whole span.
         */
        static void assertCount(LogWindowScenario s, LogWindowWatch w, long count, long from, long to, String context) {
            long saved = w.monitor.getUpdatedTime().toEpochMilli();
            for (long[] span : w.ledger.spans(saved, s.now).values()) {
                if (span[0] < to && span[1] >= from) {
                    s.features.add(span[0] >= from && span[1] < to ? "a row without per-second counts held whole"
                            : "a row without per-second counts partly held");
                }
            }
            assertEquals(w.ledger.written(from, to, saved, s.now), count, context + ". "
                    + w.ledger.visible(s.now, START));
        }

        /** Every written line was in a window judged after its row was written, unless a save came between. */
        @Override
        public void finished(LogWindowScenario s, LogWindowWatch w) {
            LogWindowLedger ledger = w.ledger;
            long lastJudged = judged.isEmpty() ? Long.MIN_VALUE : judged.get(judged.size() - 1)[1];
            for (long[] line : ledger.lines) {
                if (line[1] < 0) {
                    continue; // never written
                }
                // A row without per-second counts: a window judged must reach the end of its span.
                LogWindowLedger.Row holding = ledger.rows.get((int) line[1]);
                long second = holding.legacy() ? LogWindowLedger.spanEnd(holding) : Math.floorDiv(line[2], 1000L);
                if (second >= lastJudged) {
                    continue; // after the last window
                }
                long visibleAt = ledger.rows.get((int) line[1]).visibleAt();
                int first = firstJudgedAtOrAfter(visibleAt);
                // A save after the line starts the count afresh: windows from then on start at the save.
                long saved = ledger.saveAfter(second * 1000);
                boolean in = false;
                boolean passed = false;
                for (int e = first; e < judged.size() && !in && judged.get(e)[2] < saved; e++) {
                    // Some window ending in (last, through] holds the second: one ending in (second, second + W].
                    long[] evaluation = judged.get(e);
                    in = evaluation[0] < second + evaluation[3] && evaluation[1] > second;
                    passed |= evaluation[1] > second;
                }
                if (!in && saved != Long.MAX_VALUE && !passed) {
                    continue; // no window reached the line before the save
                }
                if (!in) {
                    fail(s.description + ": the line logged at +" + (line[0] - START) + " ms, counted at +"
                            + (line[2] - START) + " ms, written at +" + (visibleAt - START)
                            + " ms, was in no window evaluated after that. " + around(ledger, line[1], first));
                }
            }
        }

        /** The rows near a row and the evaluations from one on, relative to the start, for a failure message. */
        String around(LogWindowLedger ledger, long row, int evaluation) {
            StringBuilder text = new StringBuilder("Rows (time, visible, lines):");
            for (int r = (int) Math.max(0, row - 3); r < Math.min(ledger.rows.size(), row + 4); r++) {
                LogWindowLedger.Row near = ledger.rows.get(r);
                text.append(r == row ? " *[" : " [").append(near.sample().coverageTime().toEpochMilli() - START)
                        .append(", ").append(near.visibleAt() - START).append(", ").append(near.lines().size())
                        .append(']');
            }
            text.append(". Evaluations (last judged end, judged through, evaluated):");
            for (int w = Math.max(0, evaluation - 1); w < Math.min(judged.size(), evaluation + 4); w++) {
                text.append(" [").append(judged.get(w)[0] * 1000 - START).append(", ")
                        .append(judged.get(w)[1] * 1000 - START).append(", ").append(judged.get(w)[2] - START)
                        .append(']');
            }
            return text.toString();
        }

        /** Evaluations are in order. */
        int firstJudgedAtOrAfter(long millis) {
            int low = 0;
            int high = judged.size();
            while (low < high) {
                int middle = (low + high) >>> 1;
                if (judged.get(middle)[2] < millis) {
                    low = middle + 1;
                } else {
                    high = middle;
                }
            }
            return low;
        }

        static long second(JsonNode value, String field) {
            return Instant.parse(value.path(field).asText()).getEpochSecond();
        }
    }
}
