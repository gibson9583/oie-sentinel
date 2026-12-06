/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.log;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.function.Supplier;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.SimpleMessage;

import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;
import org.openintegrationengine.plugins.sentinel.server.evaluate.EvaluationOutcome;
import org.openintegrationengine.plugins.sentinel.server.evaluate.LogEventsEvaluator;
import org.openintegrationengine.plugins.sentinel.shared.model.SentinelSettings;
import org.openintegrationengine.plugins.sentinel.shared.model.TriggerState;

/**
 * One case of {@link LogWindowSimulationTest}: one monitor, one node, one
 * evaluator, played out as events through the real queue, matcher, counter,
 * flush and evaluator. It keeps the truth in a {@link LogWindowLedger} and
 * hands every evaluation to the test's {@link Checks}. Times are epoch
 * milliseconds.
 */
final class LogWindowScenario {

    static final long START = Instant.parse("2026-11-30T10:00:00.250Z").toEpochMilli();
    /** Lines more than this late are past what the flush waits for. */
    static final long MARGIN = LogPipeline.APPENDER_MARGIN_MILLIS;
    /** Collector, evaluator and window seconds the review named. */
    private static final int[][] NAMED = {{60, 30, 30}, {30, 45, 40}, {10, 60, 60}};
    static final int[] COLLECTORS = {10, 15, 30, 45, 60, 90};
    static final int[] EVALUATORS = {30, 45, 60, 90, 120};
    private static final int[] WINDOWS = {20, 30, 40, 60, 90, 120, 300};
    /**
     * Matches "line ab" at once. On {@link #SLOW} it takes about 60 ms per 1,000 letters on a warm Java 17
     * (measured: its regex engine cuts the backtracking short, so a short line finishes in time).
     */
    private static final String PATTERN = "(a+)+b";
    /** A second monitor's pattern: it matches every line at its first letter, the slow one included. */
    private static final String ANY_LETTER = "[a-z]";
    private static final String SLOW = "a".repeat(3_000) + "!";
    static final String FAILING = "line ab, and the engine's filter throws";

    /** What the test checks after each evaluation and at the end of the case. */
    interface Checks {
        void evaluated(LogWindowScenario scenario, LogWindowWatch watch, EvaluationOutcome outcome);

        void finished(LogWindowScenario scenario, LogWindowWatch watch);
    }

    /** A case of its own kind besides the random ones. */
    enum Special { NONE, TOO_MANY_SECONDS, LONG_WINDOW }

    final int number;
    final Random random;
    final String description;
    final SentinelSettings settings = new SentinelSettings();
    final LogPipeline pipeline;
    final long end;
    final List<String> features = new ArrayList<>();
    /** The case's monitors, sharing the pipeline: the first always, a second in some cases. */
    final List<LogWindowWatch> watches = new ArrayList<>();
    /** A 60-day window over two hours of lines: memory must follow the rows, not the window. */
    final boolean longWindow;

    // What this case does besides lines, flushes and evaluations.
    final boolean late;
    final boolean failWrites;
    final boolean backToBack;
    final long upgradeAt;
    final long failFrom;
    final long failUntil;
    /** Lines come in bursts with quiet stretches longer than the window between them. */
    final boolean bursty;
    /** A queue of one or two lines, so some are dropped, and a stretch with the matcher held up. */
    final boolean drops;
    final long slowFrom;
    final long slowUntil;
    /** A pattern some lines take past the time limit. */
    final boolean timeouts;
    /** The engine's filter throws on some lines, an internal error. */
    final boolean errors;

    /** Line indexes offered and not yet checked, oldest first, mirroring the queue. */
    final ArrayDeque<Integer> queued = new ArrayDeque<>();
    /** The message of each line that isn't plain. */
    final Map<Integer, String> messages = new HashMap<>();
    final PriorityQueue<long[]> events = new PriorityQueue<>(
            Comparator.<long[]>comparingLong(event -> event[0]).thenComparingLong(event -> event[1]));
    long now;
    long writeDelay;
    long busyUntil;
    long downUntil = Long.MIN_VALUE;
    /** Counts crashes; flushes and evaluations scheduled before one don't run after it. */
    long epoch;
    long pausedUntil = Long.MIN_VALUE;
    int flushInterval;
    Integer pendingFlushInterval;
    boolean flushWhileChecking;
    /** The appender is missing from the engine's configuration until the next flush puts it back. */
    boolean away;
    /** Restarted, and the first flush since hasn't run. */
    boolean restarted;

    LogWindowScenario(int number, Random random, LogPipeline pipeline, Special special, long seed,
            Supplier<Checks> checks) {
        this.number = number;
        this.random = random;
        this.pipeline = pipeline;
        boolean tooManySeconds = special == Special.TOO_MANY_SECONDS;
        longWindow = special == Special.LONG_WINDOW;
        int[] named = number < NAMED.length ? NAMED[number] : null;
        int collector = tooManySeconds || longWindow ? (longWindow ? 30 : 10) : named != null ? named[0] : pick(COLLECTORS);
        int evaluator = tooManySeconds || longWindow ? 60 : named != null ? named[1] : pick(EVALUATORS);
        int window = longWindow ? 60 * 86_400 : tooManySeconds ? 300 : named != null ? named[2] : pick(WINDOWS);
        boolean atMost = random.nextBoolean();
        int threshold = atMost ? random.nextInt(3) : 1 + random.nextInt(3);
        settings.setCollectorIntervalSeconds(collector);
        settings.setEvaluatorIntervalSeconds(evaluator);
        if (longWindow) {
            settings.setSampleRetentionDays(90); // a window is never longer than the retention
        }
        flushInterval = collector;
        long span = tooManySeconds ? 4_600_000L : longWindow ? 7_200_000L
                : 12L * Math.max(Math.max(collector, evaluator), window) * 1000L;
        end = START + span;
        boolean plain = named != null || tooManySeconds || longWindow;
        late = !plain && random.nextInt(3) == 0;
        failWrites = !plain && random.nextInt(5) == 0;
        backToBack = !plain && random.nextInt(5) == 0;
        upgradeAt = !plain && random.nextInt(6) == 0 ? START + random.nextInt((int) (span / 3)) : Long.MIN_VALUE;
        failFrom = tooManySeconds ? START + 300_000 : Long.MAX_VALUE;
        failUntil = tooManySeconds ? START + 4_200_000 : Long.MIN_VALUE;
        bursty = !plain && random.nextInt(4) == 0;
        drops = !plain && random.nextInt(6) == 0;
        timeouts = !plain && random.nextInt(8) == 0;
        errors = !plain && random.nextInt(6) == 0;
        watches.add(new LogWindowWatch(7, atMost, threshold, window, timeouts ? PATTERN : null, timeouts, START,
                checks.get()));
        // A second monitor on the same pipeline, saved on its own: the slow pattern's time is the first's alone.
        if (timeouts || (!plain && random.nextInt(3) == 0)) {
            boolean secondAtMost = random.nextBoolean();
            watches.add(new LogWindowWatch(8, secondAtMost, secondAtMost ? random.nextInt(3) : 1 + random.nextInt(3),
                    pick(WINDOWS), ANY_LETTER, false, START, checks.get()));
        }
        slowFrom = drops ? START + span / 5 + random.nextInt((int) (span / 2)) : Long.MAX_VALUE;
        slowUntil = drops ? slowFrom + (1 + random.nextInt(3)) * collector * 1000L : Long.MIN_VALUE;
        if (drops) {
            settings.setLogQueueCapacity(1 + random.nextInt(2)); // the flush applies it, as on a node
        }
        if (!plain) {
            if (random.nextInt(4) == 0) {
                schedule(START + span / 3 + random.nextInt((int) (span / 3)), Kind.CHANGE);
            }
            if (random.nextInt(4) == 0) {
                schedule(START + span / 5 + random.nextInt((int) (span / 2)), Kind.SAVE);
            }
            if (random.nextInt(8) == 0) {
                long off = START + span / 4 + random.nextInt((int) (span / 3));
                schedule(off, Kind.DISABLE);
                schedule(off + 1_000 + random.nextInt((int) (span / 6)), Kind.ENABLE);
            }
            if (random.nextInt(7) == 0) {
                schedule(START + span / 4 + random.nextInt((int) (span / 2)), Kind.CRASH);
            }
            if (random.nextInt(4) == 0) {
                schedule(START + span / 5 + random.nextInt((int) (span / 2)), Kind.PAUSE);
            }
            if (random.nextInt(6) == 0) {
                schedule(START + span / 5 + random.nextInt((int) (span / 2)), Kind.AWAY);
            }
        }
        for (Object[] feature : new Object[][] {{late, "late"}, {bursty, "bursts"}, {failWrites, "failed writes"},
                {backToBack, "back-to-back"}, {upgradeAt != Long.MIN_VALUE, "before upgrade"},
                {tooManySeconds, "too many seconds"}, {drops, "small queue"}, {timeouts, "slow pattern"},
                {errors, "failing filter"}, {watches.size() > 1, "two monitors"}, {longWindow, "long window"}}) {
            if ((Boolean) feature[0]) {
                features.add((String) feature[1]);
            }
        }
        description = "case " + number + " (seed " + seed + "): collector " + collector + " s, evaluator "
                + evaluator + " s, window " + window + " s, " + (atMost ? "at most " : "at least ") + threshold
                + (features.isEmpty() ? "" : ", " + String.join(", ", features));
    }

    int pick(int[] values) {
        return values[random.nextInt(values.length)];
    }

    /** Empties the pipeline, as at a start: nothing queued, nothing counted, the first row incomplete. */
    void reset() {
        pipeline.queue().reset(new SentinelSettings().getLogQueueCapacity());
        pipeline.counter().clear();
        pipeline.takeComplete();
        pipeline.markIncomplete();
        watches.forEach(watch -> watch.counting = false);
    }

    /** Plays the case out. @return how many evaluations ran */
    int run() {
        schedule(START, Kind.FLUSH);
        schedule(START + 1 + random.nextInt(settings.getEvaluatorIntervalSeconds() * 1000), Kind.EVALUATE);
        boolean heartbeat = random.nextBoolean() || failUntil > START || longWindow;
        long gap = failUntil > START ? 700 : longWindow ? 30_000
                : Math.max(1_000L, windowMillis() / (watches.get(0).threshold + 1));
        long t = START + 1 + random.nextInt(2_000);
        long burstEnd = t + windowMillis();
        while (t < end) {
            schedule(t, Kind.LINE);
            t += heartbeat ? gap * 8 / 10 + random.nextInt((int) gap / 2 + 1)
                    : 1 + (long) (-Math.log(1 - random.nextDouble()) * gap * (0.5 + random.nextDouble()));
            if (bursty && t > burstEnd) {
                t += windowMillis() + random.nextInt((int) (2 * windowMillis())); // a quiet stretch
                burstEnd = t + random.nextInt((int) windowMillis()) + 1;
            }
        }
        int evaluations = 0;
        while (!events.isEmpty()) {
            long[] event = events.poll();
            now = event[0];
            Kind kind = Kind.values()[(int) event[1]];
            if (now < downUntil && kind != Kind.START) {
                continue; // the engine is down: nothing is logged, checked, flushed or evaluated
            }
            if (event[2] != epoch && (kind == Kind.FLUSH || kind == Kind.EXTRA_FLUSH || kind == Kind.EVALUATE)) {
                continue; // scheduled before a crash
            }
            switch (kind) {
                case LINE -> offer(true);
                case BURST -> offer(false);
                case CHECK -> check();
                case FLUSH -> flush(true);
                case EXTRA_FLUSH -> flush(false);
                case EVALUATE -> evaluations += evaluate();
                case CHANGE -> LogWindowInterruptions.change(this);
                case SAVE -> LogWindowInterruptions.save(this);
                case DISABLE -> LogWindowInterruptions.disable(this);
                case ENABLE -> LogWindowInterruptions.enable(this);
                case CRASH -> LogWindowInterruptions.crash(this);
                case START -> LogWindowInterruptions.restart(this);
                case PAUSE -> LogWindowInterruptions.pause(this);
                case AWAY -> LogWindowInterruptions.goAway(this);
            }
        }
        watches.forEach(watch -> watch.checks.finished(this, watch));
        return evaluations;
    }

    long windowMillis() {
        return Math.max(watches.get(0).windowSeconds, settings.getEvaluatorIntervalSeconds()) * 1000L;
    }

    LogWindowWatch watch(int monitorId) {
        return watches.stream().filter(watch -> watch.monitor.getId() == monitorId).findFirst().orElseThrow();
    }

    /** A line no monitor counted: dropped, missed, never checked. */
    void lostToAll(int line, String why) {
        watches.forEach(watch -> watch.ledger.lost(line, why));
    }

    void schedule(long at, Kind kind) {
        events.add(new long[] {at, kind.ordinal(), epoch});
    }

    /** @param regular a line of the case's own rhythm, which in a small queue can bring a burst after it */
    void offer(boolean regular) {
        if (regular && drops && random.nextInt(4) == 0) {
            for (int extra = 2 + random.nextInt(5); extra > 0; extra--) {
                schedule(now + 1 + random.nextInt(200), Kind.BURST);
            }
        }
        long delay = 0;
        if (late && random.nextInt(3) == 0) {
            delay = random.nextInt(50) == 0 ? MARGIN + random.nextInt(3_000) : random.nextInt(900);
        }
        long time = now - delay;
        int index = -1;
        for (LogWindowWatch watch : watches) {
            index = watch.ledger.log(time, delay > MARGIN - 100); // the same index in every ledger
        }
        if (away) {
            lostToAll(index, "appender away"); // not in the engine's configuration: the line is never seen
            features.add("appender away");
            return;
        }
        String message = timeouts ? "line ab" : "line";
        if (timeouts && messages.size() < 6 && random.nextInt(25) == 0) {
            message = SLOW;
        } else if (errors && messages.size() < 6 && random.nextInt(30) == 0) {
            message = FAILING;
        }
        int depth = pipeline.queue().depth();
        long dropped = pipeline.queue().dropped();
        pipeline.queue().offer(Log4jLogEvent.newBuilder().setLevel(Level.ERROR).setLoggerName("sim")
                .setThreadName("sim").setMessage(new SimpleMessage(message)).setTimeMillis(time).build());
        if (pipeline.queue().depth() == depth) {
            // Not queued: dropped from a full queue, or no monitor counted, so the gate was closed.
            boolean full = pipeline.queue().dropped() > dropped;
            lostToAll(index, full ? "dropped" : "gate closed");
            if (full) {
                features.add("dropped");
            } else if (restarted) {
                features.add("logged before the first flush after a restart");
            }
            return;
        }
        if (!message.startsWith("line") || message.equals(FAILING)) {
            messages.put(index, message);
        }
        queued.add(index);
        int roll = random.nextInt(100);
        long check = roll < 70 ? random.nextInt(50) : roll < 95 ? 50 + random.nextInt(1_950)
                : 2_000 + random.nextInt(8_000);
        if (now >= slowFrom && now < slowUntil) {
            // The matcher is held up until the stretch ends: the flushes meanwhile find the same line waiting.
            check = slowUntil - now + random.nextInt(500);
        }
        busyUntil = Math.max(busyUntil, now + check);
        schedule(busyUntil, Kind.CHECK);
    }

    void check() {
        if (queued.isEmpty()) {
            return;
        }
        int line = queued.peek();
        assertTrue(pipeline.matcher().processNext(), description);
        queued.remove();
        checked(line);
    }

    /** After the matcher checked a line: counted by each monitor's current definition, or lost. */
    void checked(int line) {
        String message = messages.get(line);
        if (FAILING.equals(message)) {
            lostToAll(line, "internal error"); // the filter threw before any monitor saw it
            features.add("internal error");
            return;
        }
        Map<Integer, Long> timedOut = new HashMap<>();
        for (LogWindowWatch watch : watches) {
            // Whether the current definition counts it: a line from before the switch is skipped unchecked.
            boolean counts = watch.counting && watch.ledger.lines.get(line)[0] >= watch.countsFrom;
            if (SLOW.equals(message) && counts && watch.timesOut) {
                timedOut.put(watch.monitor.getId(), 1L);
                watch.ledger.lost(line, "timed out"); // past this monitor's own time limit
                features.add("timed out");
            } else if (!counts) {
                watch.ledger.lost(line, "not counted"); // not counting, or logged before the save it is counted under
            } else {
                watch.ledger.counted(line, Math.max(watch.ledger.lines.get(line)[0], pipeline.counter().covered()));
                watch.countedSinceFlush.add(line);
                if (SLOW.equals(message)) {
                    features.add("slow line counted by another monitor");
                }
            }
        }
        if (SLOW.equals(message)) {
            // Only the slow pattern ran out of time; taking the count leaves its row alone marked incomplete.
            assertEquals(timedOut, pipeline.counter().drainTimedOut(), description);
        }
    }

    void flush(boolean regular) {
        long collector = flushInterval * 1000L;
        int roll = random.nextInt(100);
        writeDelay = !regular ? random.nextInt(50) : roll < 80 ? random.nextInt(300)
                : roll < 95 ? 300 + random.nextInt(4_700) : random.nextInt((int) (2 * collector));
        if (!queued.isEmpty() && random.nextInt(5) == 0) {
            // The flush runs while the oldest queued line is being checked.
            flushWhileChecking = true;
            int line = queued.remove();
            assertTrue(pipeline.matcher().processNext(), description);
            assertTrue(!flushWhileChecking, description + ": the flush ran inside the check");
            checked(line);
        } else {
            runFlush();
        }
        if (!regular) {
            return;
        }
        // The flush job never runs twice at once: the next run starts once this one's row is written.
        long next = Math.max(now + collector, now + writeDelay);
        if (next < end + collector) {
            schedule(next, Kind.FLUSH);
        }
        long extra = now + writeDelay + 1 + random.nextInt(300);
        if (backToBack && random.nextInt(8) == 0 && extra + 100 < next) {
            schedule(extra, Kind.EXTRA_FLUSH); // a refire straight after this run, as after an overrun
        }
        if (pendingFlushInterval != null) {
            flushInterval = pendingFlushInterval; // the interval change reaches the flush one run late
            pendingFlushInterval = null;
        }
    }

    /** One flush job run, keeping track of what its refresh drops. */
    void runFlush() {
        for (LogWindowWatch watch : watches) {
            if (watch.savedSinceRefresh || !watch.monitor.isEnabled()) {
                // The refresh replaces or removes the monitor's entry, and its unwritten tally with it.
                watch.countedSinceFlush.forEach(line -> watch.ledger.lost(line, "tally replaced"));
                watch.countedSinceFlush.clear();
            }
        }
        long at = now;
        LogMatchFlushJob.flush(pipeline, "node-a", () -> Instant.ofEpochMilli(at));
        for (LogWindowWatch watch : watches) {
            if (watch.savedSinceRefresh || watch.counting != watch.monitor.isEnabled()) {
                // From the later of the save and the switch, as the counter does.
                watch.countsFrom = Math.max(watch.monitor.getUpdatedTime().toEpochMilli(), at);
            }
            watch.counting = watch.monitor.isEnabled();
            watch.savedSinceRefresh = false;
        }
        restarted = false;
    }

    /** The flush's check that the appender is attached: puts it back when it was missing. */
    boolean putBack() {
        boolean wasAway = away;
        away = false;
        return wasAway;
    }

    /** Called by the flush, through the mocked repository. */
    void written(List<MatchSample> samples) {
        assertEquals(samples.size(), samples.stream().map(MatchSample::monitorId).distinct().count(), description);
        if ((failWrites && random.nextInt(8) == 0) || (now >= failFrom && now < failUntil)) {
            throw new IllegalStateException("simulated write failure"); // the counts wait for the next flush
        }
        for (MatchSample sample : samples) {
            watch(sample.monitorId()).wrote(this, sample);
        }
    }

    /** Called by the evaluator, through the mocked repository. */
    List<MatchSample> visibleRows(int monitorId, Instant from, Instant to) {
        return watch(monitorId).visibleRows(from, to, now);
    }

    int evaluate() {
        if (now < pausedUntil) {
            schedule(pausedUntil, Kind.EVALUATE);
            return 0;
        }
        long next = now + settings.getEvaluatorIntervalSeconds() * 1000L + random.nextInt(500);
        if (next < end) {
            schedule(next, Kind.EVALUATE);
        }
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        int evaluated = 0;
        for (LogWindowWatch watch : watches) {
            if (!watch.monitor.isEnabled()) {
                continue; // the evaluator lists enabled monitors only
            }
            watch.reads.clear();
            Instant at = Instant.ofEpochMilli(now);
            long before = threads.getThreadAllocatedBytes(Thread.currentThread().getId());
            EvaluationOutcome outcome = LogEventsEvaluator.evaluate(watch.monitor, at, settings, watch.prior);
            watch.allocated = threads.getThreadAllocatedBytes(Thread.currentThread().getId()) - before;
            watch.checks.evaluated(this, watch, outcome);
            if (!LogEventsEvaluator.judgedNothing(outcome)) {
                // What the database keeps across a restart, as the evaluator job stores it: an evaluation that
                // judged nothing new stores nothing.
                watch.prior = new TriggerState();
                watch.prior.setMonitorId(watch.monitor.getId());
                watch.prior.setLastValueJson(outcome.getValueJson());
                watch.prior.setLastEvaluatedTime(at);
            }
            evaluated++;
        }
        return evaluated;
    }

    enum Kind {
        LINE, BURST, CHECK, FLUSH, EXTRA_FLUSH, EVALUATE, CHANGE, SAVE, DISABLE, ENABLE, CRASH, START, PAUSE, AWAY
    }
}
