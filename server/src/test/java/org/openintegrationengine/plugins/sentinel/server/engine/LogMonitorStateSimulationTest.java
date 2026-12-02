/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mockStatic;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import com.fasterxml.jackson.databind.JsonNode;

import org.openintegrationengine.plugins.sentinel.server.alert.ActionDispatcher;
import org.openintegrationengine.plugins.sentinel.server.db.AlertEventRepository;
import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;
import org.openintegrationengine.plugins.sentinel.server.db.MatchSampleRepository;
import org.openintegrationengine.plugins.sentinel.server.db.MonitorRepository;
import org.openintegrationengine.plugins.sentinel.server.db.TriggerStateRepository;
import org.openintegrationengine.plugins.sentinel.server.evaluate.EvaluationOutcome;
import org.openintegrationengine.plugins.sentinel.server.evaluate.LogEventsEvaluator;
import org.openintegrationengine.plugins.sentinel.server.log.LogMatchTestDatabase;
import org.openintegrationengine.plugins.sentinel.server.service.SettingsService;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertEvent;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertKind;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.SubjectType;
import org.openintegrationengine.plugins.sentinel.shared.model.TriggerState;

/**
 * A seeded random simulation of Log monitors through TriggerEvaluatorJob on
 * the real Derby schema: count rows written every collector interval from
 * lines that come in busy and quiet stretches, evaluations every evaluator
 * interval (often shorter than the collector's, so evaluations in a row see
 * the same window), and saves just before or after an evaluation, some with
 * the save time rounded to the second as MySQL's DATETIME stores it. Only the
 * dispatcher and the engine's channel lookups are replaced. Each evaluation's
 * verdict comes from the real evaluator; this test then holds the state
 * machine to what the verdicts of distinct windows say:
 *
 * <ul>
 *   <li>an evaluation is told nothing is new exactly when this test's own
 *       account of the rows says no reporting row has covered a second past
 *       the last judged end; such an evaluation counts no breach or OK;</li>
 *   <li>a notification fires exactly when the monitor is armed and the
 *       minimum consecutive breaches is reached; it re-arms on an OK and once
 *       per save;</li>
 *   <li>a problem opens exactly when that minimum is reached with none
 *       open;</li>
 *   <li>a problem that clears after a set time clears at the first
 *       evaluation that time after its last breach that is not a breach,
 *       never earlier; one that clears on the condition clears at the first
 *       OK;</li>
 *   <li>an open problem still gets its repeat and escalation check, once, at
 *       every evaluation with nothing new that leaves it open.</li>
 * </ul>
 */
class LogMonitorStateSimulationTest {

    private static final long SEED = 20_261_201L;
    private static final int CASES = 40;
    private static final int EVALUATIONS = 40;
    private static final Instant BASE = Instant.parse("2026-11-01T00:00:00.137Z");
    private static final int[] COLLECTORS = {10, 30, 60, 90};
    private static final int[] EVALUATORS = {30, 45, 60};
    private static final int[] WINDOWS = {30, 60, 120};
    private static final int[] CLEAR_AFTER = {60, 120, 240};

    private LogMatchTestDatabase database;
    private MockedStatic<ActionDispatcher> dispatch;
    private MockedStatic<ScopeResolver> scope;
    /** Calls to the dispatcher's repeat and escalation check. */
    private int repeatChecks;

    @BeforeEach
    void setUp() throws Exception {
        database = new LogMatchTestDatabase();
        dispatch = mockStatic(ActionDispatcher.class);
        dispatch.when(() -> ActionDispatcher.onRepeatCheck(any(), any())).thenAnswer(call -> {
            repeatChecks++;
            return null;
        });
        scope = mockStatic(ScopeResolver.class);
        scope.when(() -> ScopeResolver.channelName(anyString())).thenAnswer(call -> "name of " + call.getArgument(0));
        scope.when(() -> ScopeResolver.resolveStartedChannelSet(any())).thenAnswer(call -> new ScopeResolver.ChannelResolution());
        scope.when(() -> ScopeResolver.strictGroupChannelIds(anyString())).thenReturn(Set.of());
        scope.when(() -> ScopeResolver.strictTagChannelIds(anyString())).thenReturn(Set.of());
    }

    @AfterEach
    void tearDown() throws Exception {
        scope.close();
        dispatch.close();
        database.close();
    }

    @Test
    void notificationsProblemsAndTimeoutsFollowTheVerdictsOfDistinctWindows() throws Exception {
        Random random = new Random(SEED);
        Map<String, Integer> seen = new TreeMap<>();
        for (int n = 0; n < CASES; n++) {
            new Case(n, random, seen).run();
        }
        for (String event : List.of("evaluation", "nothing new", "save", "rounded save", "notification",
                "re-armed by a save", "problem opened", "cleared on time", "cleared on the condition",
                "cleared on time while nothing new was counted", "repeat check while nothing new")) {
            assertTrue(seen.getOrDefault(event, 0) > 0, "nothing played out \"" + event + "\": " + seen);
        }
    }

    /** One monitor over {@link #EVALUATIONS} evaluations. */
    private final class Case {
        final int number;
        final Random random;
        final Map<String, Integer> seen;
        final Monitor monitor;
        final String description;
        final int collector;
        final int evaluator;
        final int window;
        final boolean notification;
        final boolean atMost;
        final int threshold;
        final int minBreaches;
        final boolean timeout;
        final int clearAfter;
        final Instant start;

        final List<Instant> lines = new ArrayList<>();
        final PriorityQueue<Object[]> events = new PriorityQueue<>((a, b) -> ((Instant) a[0]).compareTo((Instant) b[0]));

        // The model, from the rows written and the verdicts.
        Long lastJudged;
        boolean savedSinceEvaluation;
        boolean armed = true;
        int consecutive;
        Instant lastBreach;
        Instant lastRow;
        int lineIndex;

        Case(int number, Random random, Map<String, Integer> seen) throws Exception {
            this.number = number;
            this.random = random;
            this.seen = seen;
            collector = pick(COLLECTORS);
            evaluator = pick(EVALUATORS);
            window = pick(WINDOWS);
            notification = random.nextInt(3) == 0;
            atMost = random.nextInt(3) == 0;
            threshold = atMost ? random.nextInt(2) : 1 + random.nextInt(3);
            minBreaches = 1 + random.nextInt(3);
            timeout = random.nextBoolean();
            clearAfter = pick(CLEAR_AFTER);
            start = BASE.plus(number, ChronoUnit.DAYS);
            database.collectorIntervalSeconds(collector);
            database.setting("evaluator.interval.seconds", evaluator);
            monitor = database.logMonitor("case " + number, "{\"condition\":\"" + (atMost ? "AT_MOST" : "AT_LEAST")
                    + "\",\"threshold\":" + threshold + ",\"windowSeconds\":" + window + ",\"outcome\":\""
                    + (notification ? "NOTIFICATION" : "PROBLEM") + "\",\"clearMode\":\""
                    + (timeout ? "TIMEOUT" : "CONDITION") + "\",\"clearAfterSeconds\":" + clearAfter + "}");
            monitor.setMinConsecutiveBreaches(minBreaches);
            monitor.setUpdatedTime(start);
            MonitorRepository.updateMonitor(monitor);
            description = "case " + number + " (seed " + SEED + "): collector " + collector + " s, evaluator "
                    + evaluator + " s, window " + window + " s, " + (atMost ? "at most " : "at least ") + threshold
                    + ", " + (notification ? "notification" : "problem") + ", " + minBreaches + " in a row, "
                    + (timeout ? "clears " + clearAfter + " s after its last breach" : "clears on the condition");
        }

        int pick(int[] values) {
            return values[random.nextInt(values.length)];
        }

        void run() throws Exception {
            Instant end = start.plusSeconds((long) EVALUATIONS * evaluator + evaluator);
            long effectiveWindow = Math.max(window, evaluator) * 1000L;
            // Busy and quiet stretches of one to four windows each.
            Instant at = start.plusMillis(500 + random.nextInt(2_000));
            boolean busy = random.nextBoolean();
            while (at.isBefore(end)) {
                Instant stretchEnd = at.plusMillis(effectiveWindow + random.nextInt((int) (3 * effectiveWindow)));
                long gap = effectiveWindow / (threshold + 3);
                for (; busy && at.isBefore(stretchEnd); at = at.plusMillis(gap / 2 + random.nextInt((int) gap))) {
                    lines.add(at);
                }
                at = stretchEnd;
                busy = !busy;
            }
            for (Instant flush = start.plusMillis(1_000 + random.nextInt(collector * 1000)); flush.isBefore(end);
                    flush = flush.plusSeconds(collector)) {
                events.add(new Object[] {flush, "flush"});
            }
            Instant evaluation = start.plusMillis(1 + random.nextInt(evaluator * 1000));
            for (int i = 0; i < EVALUATIONS; i++, evaluation = evaluation.plusSeconds(evaluator)) {
                events.add(new Object[] {evaluation, "evaluate"});
                if (random.nextInt(10) == 0) {
                    // A save just before or just after an evaluation. MySQL's DATETIME stores it rounded to
                    // the second: up past the evaluation after it, or down before the evaluation before it.
                    Instant saved = random.nextBoolean() ? evaluation.minusMillis(1 + random.nextInt(900))
                            : evaluation.plusMillis(1 + random.nextInt(900));
                    boolean rounded = random.nextBoolean();
                    events.add(new Object[] {saved, rounded ? "rounded save" : "save"});
                }
            }
            lastRow = start;
            while (!events.isEmpty()) {
                Object[] event = events.poll();
                Instant now = (Instant) event[0];
                switch ((String) event[1]) {
                    case "flush" -> flush(now);
                    case "evaluate" -> evaluate(now);
                    default -> save(now, event[1].equals("rounded save"));
                }
            }
        }

        /** A row stamped a second before the flush, counting the lines since the previous row by their second. */
        void flush(Instant now) {
            Instant stamp = now.minusSeconds(1);
            TreeMap<Long, Long> seconds = new TreeMap<>();
            for (; lineIndex < lines.size() && !lines.get(lineIndex).isAfter(stamp); lineIndex++) {
                if (lines.get(lineIndex).isAfter(lastRow)) {
                    seconds.merge(lines.get(lineIndex).getEpochSecond(), 1L, Long::sum);
                }
            }
            long count = seconds.values().stream().mapToLong(Long::longValue).sum();
            StringBuilder json = new StringBuilder("{");
            seconds.forEach((second, lines) -> json.append(json.length() > 1 ? "," : "").append('"').append(second)
                    .append("\":").append(lines));
            MatchSampleRepository.insertSamples(List.of(new MatchSample(null, "node-a", monitor.getId(), null, stamp,
                    count, null, true, count == 0 ? null : json.append('}').toString())));
            lastRow = stamp;
        }

        void save(Instant now, boolean rounded) {
            Instant saved = rounded ? Instant.ofEpochSecond(Math.floorDiv(now.toEpochMilli() + 500, 1000L)) : now;
            monitor.setUpdatedTime(saved);
            savedSinceEvaluation = true;
            seen.merge(rounded ? "rounded save" : "save", 1, Integer::sum);
        }

        void evaluate(Instant now) throws Exception {
            TriggerState prior = TriggerStateRepository.getTriggerState(monitor.getId(), SubjectType.SERVER, null, null);
            EvaluationOutcome outcome = LogEventsEvaluator.evaluate(monitor, now, SettingsService.get(), prior);
            JsonNode value = Json.mapper().readTree(outcome.getValueJson());
            String windowStart = value.path("windowStart").asText();
            String windowEnd = value.path("windowEnd").asText();
            EvaluationOutcome.Result verdict = outcome.getResult();
            // This test's own account of what is new, from the rows it wrote: the newest second covered, if
            // the newest row read (from the save on) is within two collector intervals of now, and whether
            // that is past the last end judged.
            Instant saved = monitor.getUpdatedTime();
            long first = saved.getEpochSecond();
            boolean reporting = !lastRow.isBefore(saved) && !lastRow.isBefore(now.minusSeconds(2L * collector));
            long covered = lastRow.getEpochSecond();
            long last = Math.max(lastJudged == null ? first : lastJudged, first);
            boolean nothingNew = !reporting || covered <= last;
            assertEquals(nothingNew, LogEventsEvaluator.judgedNothing(outcome), description + ", evaluation at +"
                    + (now.toEpochMilli() - start.toEpochMilli()) + " ms: what is new");
            if (!nothingNew) {
                assertEquals(covered - last, value.path("windows").asLong(), "every window ending since " + last);
            }
            Long openBefore = prior == null ? null : prior.getOpenAlertEventId();
            int notificationsBefore = notifications();
            int repeatsBefore = repeatChecks;

            TriggerEvaluatorJob.evaluateMonitor(monitor, now);

            int repeats = repeatChecks - repeatsBefore;

            TriggerState after = TriggerStateRepository.getTriggerState(monitor.getId(), SubjectType.SERVER, null, null);
            Long openAfter = after == null ? null : after.getOpenAlertEventId();
            int fired = notifications() - notificationsBefore;
            String context = description + ", evaluation at +" + (now.toEpochMilli() - start.toEpochMilli())
                    + " ms: " + verdict + " over [" + windowStart + ", " + windowEnd + ")";
            seen.merge("evaluation", 1, Integer::sum);

            boolean afresh = savedSinceEvaluation && openBefore == null && prior != null;
            boolean again = nothingNew;
            if (afresh && !armed && notification) {
                seen.merge("re-armed by a save", 1, Integer::sum);
            }
            savedSinceEvaluation = false;
            if (afresh) {
                armed = true;
                consecutive = 0;
            }
            if (again) {
                seen.merge("nothing new", 1, Integer::sum);
            } else {
                lastJudged = covered;
            }

            if (notification) {
                int expected = 0;
                if (!again) {
                    if (verdict == EvaluationOutcome.Result.BREACH) {
                        if (armed && ++consecutive >= minBreaches) {
                            expected = 1;
                            armed = false;
                            consecutive = 0;
                        }
                    } else {
                        armed |= verdict == EvaluationOutcome.Result.OK;
                        consecutive = 0;
                    }
                }
                assertEquals(expected, fired, context + ": notifications");
                if (fired > 0) {
                    seen.merge("notification", 1, Integer::sum);
                }
                return;
            }

            boolean breach = !again && verdict == EvaluationOutcome.Result.BREACH;
            if (again && openBefore == null) {
                assertEquals(0, repeats, context + ": no problem open, so no repeat check");
            }
            if (openBefore == null) {
                if (!again) {
                    consecutive = breach ? consecutive + 1 : 0;
                }
                boolean opens = breach && consecutive >= minBreaches;
                assertEquals(opens, openAfter != null, context + ": " + consecutive + " breaches in a row, "
                        + minBreaches + " needed");
                if (opens) {
                    seen.merge("problem opened", 1, Integer::sum);
                    lastBreach = now;
                    consecutive = 0;
                }
                return;
            }
            if (breach) {
                lastBreach = now;
                consecutive++;
                assertEquals(openBefore, openAfter, context + ": a breach keeps the problem open");
                return;
            }
            boolean clears;
            if (timeout) {
                clears = !now.isBefore(lastBreach.plusSeconds(clearAfter));
            } else {
                clears = !again && verdict == EvaluationOutcome.Result.OK;
            }
            assertEquals(clears, openAfter == null, context + ": last breach at +"
                    + (lastBreach.toEpochMilli() - start.toEpochMilli()) + " ms");
            if (again) {
                assertEquals(clears ? 0 : 1, repeats,
                        context + ": repeat and escalation checks while nothing new");
                if (!clears) {
                    seen.merge("repeat check while nothing new", 1, Integer::sum);
                }
            }
            if (clears) {
                seen.merge(timeout ? (again ? "cleared on time while nothing new was counted" : "cleared on time")
                        : "cleared on the condition", 1, Integer::sum);
                consecutive = 0;
                if (timeout) {
                    seen.merge("cleared on time", 1, Integer::sum);
                }
            } else if (!again) {
                consecutive = 0;
            }
        }

        int notifications() {
            int count = 0;
            for (AlertEvent event : AlertEventRepository.listRecentAlertEvents(100_000, AlertKind.NOTIFICATION)) {
                if (monitor.getId().equals(event.getMonitorId())) {
                    count++;
                }
            }
            return count;
        }
    }
}
