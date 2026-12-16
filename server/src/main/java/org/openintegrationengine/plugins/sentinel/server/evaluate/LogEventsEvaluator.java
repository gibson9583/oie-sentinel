/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.evaluate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PrimitiveIterator;
import java.util.Set;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;
import org.openintegrationengine.plugins.sentinel.server.db.MatchSampleRepository;
import org.openintegrationengine.plugins.sentinel.server.db.NodeLeaseRepository;
import org.openintegrationengine.plugins.sentinel.server.log.LogEventsConfig;
import org.openintegrationengine.plugins.sentinel.server.log.LogMatchCounter;
import org.openintegrationengine.plugins.sentinel.server.service.SettingsService;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.SentinelSettings;
import org.openintegrationengine.plugins.sentinel.shared.model.TriggerState;

/**
 * Evaluates a Log monitor's condition, summed over every node's rows in
 * {@code sentinel_match_sample}. BREACH means the condition is true.
 *
 * <p>A window is named by the second it ends: the window ending at {@code
 * E} is the {@code W} seconds before it. Each window is judged once, by the
 * first evaluation that finds its counts in: every window ending after the
 * last judged end and no later than the newest second every reporting node
 * has covered (see {@link LogWindowCount#end}). The last judged end is kept
 * in the trigger state's value JSON ({@code judgedThrough}), so it outlives a
 * restart. Usually that is one window or a few; after a late evaluation, or
 * with a collector interval longer than the evaluator's, it is every window
 * ending in the stretch since, those reaching back over the previous end
 * included, so no line and no quiet stretch is missed and a threshold keeps
 * its meaning. When nothing new is covered, nothing is judged (see {@link
 * #judgedNothing}), and the trigger counts no breach or OK. Catch-up never
 * reaches further back than the sample retention. When delayed rows add
 * exact counts to historical windows, those windows can prove a new positive
 * breach. Per-writer row ids are kept with the cursor for comparison and
 * survive a leader change.</p>
 *
 * <p>One verdict comes from all the windows judged (see {@link #decide}).
 * Only lines whose own second is in a window count in it, including lines in
 * a row written late. A row that kept only its line count counts in a window
 * only when the window holds all the time its lines can be in (see {@link
 * LogWindowCount}). A window is <b>complete</b> when {@link
 * LogWindowCount} says so and every node with a live Sentinel presence lease
 * has count rows in the evaluation. A count is positive evidence however incomplete
 * the rows: "at least N" breaches on it, and "at most N" is false once every
 * window's count exceeds N. Declaring "at least N" false (which clears a
 * problem) or "at most N" true needs complete windows; otherwise the verdict
 * is INSUFFICIENT_DATA, which neither opens nor clears. Each occurrence, as a
 * problem, is "at least 1".</p>
 *
 * <p>Rows written before the monitor was last saved are left out, and so are
 * seconds before the save: saving starts the count afresh, so lines the old
 * definition matched never count under the new one. A window is complete
 * only once a node's rows cover it from its start, so after a save a window
 * must pass before a low count is evidence.</p>
 *
 * <p>The window is clamped at run time to between the evaluator interval and
 * the sample retention, so settings changed after the monitor was saved
 * don't ask for rows already pruned. The value JSON shows the window used.</p>
 *
 * <p>Value JSON: {@code {"condition", "count", "threshold", "windowSeconds",
 * "windowStart", "windowEnd", "judgedThrough", "windows", "spanStart",
 * "spanCount", "savedAt", "perNode": {nodeId: count}, "verdict"}}: the
 * deciding window, its count and per-node counts; the end judged through,
 * how many windows were judged, and {@code spanCount}, the lines newly
 * covered since {@code spanStart}: every line whose own second is newly
 * covered, and all the lines of every row without per-second counts whose
 * own second (where its counting had reached) is newly covered. Each such
 * row is in one evaluation's {@code spanCount}, since evaluations cover
 * seconds that don't overlap. When some of the lines are such a row's, {@code
 * "spanCountWithoutSeconds"} says how many: their own seconds aren't known,
 * and they can be from before {@code spanStart}. Plus {@code "lastBreach"} on
 * a breach and {@code "matches"} (the deciding window's newest {@link
 * LogMatchCounter#MAX_SAMPLES} lines, oldest first, from the rows the window
 * counts) when the monitor includes them.</p>
 */
public final class LogEventsEvaluator {

    private static final Logger log = LoggerFactory.getLogger(LogEventsEvaluator.class);

    /**
     * How many collector intervals a node's rows may be apart while it counts
     * as watching: before the window's start, between two rows, and before now.
     */
    static final int COVERAGE_INTERVALS = 2;

    private LogEventsEvaluator() {
    }

    /** {@link #evaluate(Monitor, Instant, SentinelSettings)} with the stored settings. */
    public static EvaluationOutcome evaluate(Monitor monitor, Instant now) {
        return evaluate(monitor, now, SettingsService.get());
    }

    /** {@link #evaluate(Monitor, Instant, SentinelSettings, TriggerState)} with no previous evaluation. */
    public static EvaluationOutcome evaluate(Monitor monitor, Instant now, SentinelSettings settings) {
        return evaluate(monitor, now, settings, null);
    }

    /**
     * @param settings the tick's settings, read once for every Log monitor
     * @param prior    the monitor's trigger state, whose value JSON says where
     *                 the previous evaluation's window ended, or {@code null}
     *                 when it has none
     */
    public static EvaluationOutcome evaluate(Monitor monitor, Instant now, SentinelSettings settings,
            TriggerState prior) {
        LogEventsConfig config = LogEventsConfig.lenient(monitor.getId(), monitor.getConfigJson());
        if (config == null) {
            ObjectNode invalid = Json.mapper().createObjectNode();
            invalid.put("invalidConfig", true);
            // Stored as the trigger's value, so it keeps the judged end: once the
            // config is fixed, judging goes on from there.
            Instant judged = prior == null ? null : judgedThrough(prior);
            if (judged != null) {
                invalid.put("judgedThrough", judged.toString());
            }
            return EvaluationOutcome.insufficientData(Json.write(invalid));
        }
        long length = windowSeconds(config, settings);
        int collectorSeconds = settings.getCollectorIntervalSeconds();
        long allowance = COVERAGE_INTERVALS * (long) collectorSeconds;
        // Counting starts at the save: rows from before it are not read, and
        // the seconds before the save's second count nothing.
        Instant saved = monitor.getUpdatedTime();
        long first = saved == null ? Long.MIN_VALUE : saved.getEpochSecond();
        long retention = settings.getSampleRetentionDays() * 86_400L;
        boolean legacyPrior = prior != null && judgedThrough(prior) == null && prior.getLastEvaluatedTime() != null;
        Long previous = previousEnd(prior, length, allowance);

        // Read from the allowance before the earliest window this could judge:
        // the newest second covered is at most an allowance before now.
        long newestLast = now.getEpochSecond() - allowance - 2;
        Long since = previous != null ? previous : saved != null ? Long.valueOf(first) : null;
        long base = since != null ? Math.min(since, newestLast) : newestLast;
        base = Math.max(base, newestLast - retention);
        Instant from = countedFrom(monitor, Instant.ofEpochSecond(base - length - allowance));
        List<MatchSample> rows = MatchSampleRepository.listCountRows(monitor.getId(), from, now);
        Instant end = LogWindowCount.end(rows, now, collectorSeconds);
        if (end == null && previous == null) {
            return nothingNew(config, length, now.getEpochSecond(), saved);
        }
        long covered = end == null ? previous : end.getEpochSecond();
        // Judge every new end that the reporting nodes have reached, up to the retention limit.
        long last = previous != null ? previous : first != Long.MIN_VALUE ? first : covered - 1;
        last = Math.max(last, Math.max(first, covered - retention));
        long judged = Math.max(0, covered - last);

        LogEventsConfig.Condition condition = config.condition();
        int threshold = condition == LogEventsConfig.Condition.EACH ? 1 : config.threshold();
        boolean atMost = condition == LogEventsConfig.Condition.AT_MOST;
        boolean needsActive = judged > 0 && !legacyPrior || !atMost && previous != null;
        Set<String> active = needsActive ? activeNodes() : null;
        LogWindowCount.Windows forward = judged == 0 ? null
                : LogWindowCount.judge(rows, length, last + 1, covered, first, now, allowance);
        // A legacy trigger state or an unavailable registry cannot establish completeness.
        Decision decision = forward == null ? null : decide(forward, atMost, threshold,
                !legacyPrior && active != null && hasRowsForActiveNodes(rows, active));
        LogWindowCount.Windows windows = forward;
        boolean lateBreach = false;
        LogLateCounts late = null;
        if (!atMost) {
            long cutoff = now.getEpochSecond() - retention;
            late = new LogLateCounts(prior, saved, cutoff);
            late.observe(rows);
            if (previous != null) {
                LogLateCounts.Breach replay = late.find(monitor, rows, from, active, previous,
                        length, first, cutoff, now, allowance, threshold);
                if (replay != null && (decision == null || !Boolean.TRUE.equals(decision.breached())
                        || replay.windows().count(replay.end()) > windows.count(decision.end()))) {
                    windows = replay.windows();
                    decision = new Decision(replay.end(), true);
                    lateBreach = true;
                }
            }
        }
        if (decision == null) {
            return nothingNew(config, length, last, saved);
        }
        long decidingEnd = decision.end();
        long count = windows.count(decidingEnd);
        ObjectNode perNode = Json.mapper().createObjectNode();
        Map<String, Long> byNode = windows.perNode(decidingEnd);
        byNode.forEach(perNode::put);
        Instant windowStart = Instant.ofEpochSecond(decidingEnd - length);
        Instant windowEnd = Instant.ofEpochSecond(decidingEnd);

        ObjectNode value = Json.mapper().createObjectNode();
        value.put("condition", condition.name());
        value.put("count", count);
        value.put("threshold", threshold);
        value.put("windowSeconds", length);
        value.put("windowStart", windowStart.toString());
        value.put("windowEnd", windowEnd.toString());
        value.put("judgedThrough", Instant.ofEpochSecond(Math.max(last, covered)).toString());
        value.put("windows", judged);
        value.put("spanStart", Instant.ofEpochSecond(last).toString());
        value.put("spanCount", forward == null ? 0 : forward.linesNewlyCovered(last, covered));
        long withoutSeconds = forward == null ? 0 : forward.linesWithoutSeconds(last, covered);
        if (withoutSeconds > 0) {
            value.put("spanCountWithoutSeconds", withoutSeconds);
        }
        if (saved != null) {
            value.put("savedAt", saved.toString()); // the definition this judged; see LogMonitorEvaluation
        }
        value.set("perNode", perNode);
        Boolean breached = decision.breached();
        if (Boolean.TRUE.equals(breached)) {
            value.put("lastBreach", now.toString());
        }
        value.put("verdict", breached == null ? "INSUFFICIENT_DATA" : breached ? "BREACH" : "OK");
        if (config.includeMatches()) {
            LogWindowCount.Windows decidingWindows = windows;
            value.set("matches", recentMatches(monitor.getId(), byNode, windowStart, windowEnd,
                    countedFrom(monitor, windowStart.minusSeconds(allowance)),
                    windows.rowsHoldingTheWindowEndBy(decidingEnd), now,
                    sample -> decidingWindows.countsRow(sample.nodeId(), sample.sampleTime(), sample.matchCount(),
                            decidingEnd)));
        }
        if (late != null) {
            late.write(value, active, now.getEpochSecond());
        }
        if (lateBreach) {
            value.put("lateBreach", true);
        }
        String valueJson = Json.write(value);

        if (breached == null) {
            return EvaluationOutcome.insufficientData(valueJson);
        }
        if (!breached) {
            return EvaluationOutcome.ok(valueJson);
        }
        String bound = condition == LogEventsConfig.Condition.EACH ? ""
                : String.format(" (%s %d)", atMost ? "at most" : "at least", threshold);
        String within = lateBreach ? String.format("in %ds ending at %s", length, windowEnd)
                : judged == 1 ? String.format("in the last %ds", length)
                : String.format("in %ds, within the last %ds", length, covered - last + length - 1);
        return EvaluationOutcome.breach(valueJson, String.format("%d matching log %s %s%s",
                count, count == 1 ? "line" : "lines", within, bound));
    }

    private static Set<String> activeNodes() {
        try {
            return NodeLeaseRepository.listActiveSentinelNodeIds();
        } catch (RuntimeException failure) {
            // The repository logs the failure. The counts can still prove a threshold was reached.
            return null;
        }
    }

    private static boolean hasRowsForActiveNodes(List<MatchSample> rows, Set<String> active) {
        // A live node can have no rows in this read after a save or a write outage.
        Set<String> missing = new HashSet<>(active);
        for (MatchSample row : rows) {
            missing.remove(row.nodeId());
            if (missing.isEmpty()) {
                return true;
            }
        }
        return missing.isEmpty();
    }

    /** The window a verdict comes from, by its end second, and the verdict: breached, not, or {@code null}. */
    private record Decision(long end, Boolean breached) {
    }

    /**
     * One verdict for every window this evaluation judged. "At least N" is
     * breached when any of them has at least N lines, and not breached only
     * when every one is complete with fewer. "At most N" is breached when one
     * complete window has at most N, and not breached when every one has more
     * (a count over N is evidence however incomplete). The window reported is
     * the one deciding it: the most lines for "at least", the fewest for "at
     * most" (complete ones first when that breaches), the latest of equals.
     *
     * @param trusted whether a window can count as complete at all
     */
    private static Decision decide(LogWindowCount.Windows windows, boolean atMost, int threshold, boolean trusted) {
        long extreme = windows.firstEnd();
        long quiet = Long.MIN_VALUE;
        boolean everyComplete = trusted;
        // Each piece's windows share a count and a completeness, so its last stands for all of them.
        for (PrimitiveIterator.OfLong ends = windows.pieceEnds(); ends.hasNext(); ) {
            long end = ends.nextLong();
            long count = windows.count(end);
            boolean complete = trusted && windows.complete(end);
            everyComplete &= complete;
            long best = windows.count(extreme);
            if (atMost ? count <= best : count >= best) {
                extreme = end;
            }
            if (atMost && complete && count <= threshold && (quiet == Long.MIN_VALUE || count <= windows.count(quiet))) {
                quiet = end;
            }
        }
        long most = windows.count(extreme);
        if (atMost) {
            if (quiet != Long.MIN_VALUE) {
                return new Decision(quiet, Boolean.TRUE);
            }
            return new Decision(extreme, most > threshold ? Boolean.FALSE : null);
        }
        return new Decision(extreme, most >= threshold ? Boolean.TRUE : everyComplete ? Boolean.FALSE : null);
    }

    /**
     * The outcome when no counting node has covered a new second since the
     * last judged end: no window is judged, so the trigger counts no breach
     * or OK (see {@link #judgedNothing}).
     */
    private static EvaluationOutcome nothingNew(LogEventsConfig config, long length, long last, Instant saved) {
        ObjectNode value = Json.mapper().createObjectNode();
        value.put("condition", config.condition().name());
        value.put("windowSeconds", length);
        value.put("judgedThrough", Instant.ofEpochSecond(last).toString());
        value.put("windows", 0);
        if (saved != null) {
            value.put("savedAt", saved.toString());
        }
        return EvaluationOutcome.insufficientData(Json.write(value));
    }

    /** Whether the evaluation judged no window, because nothing new was counted. */
    public static boolean judgedNothing(EvaluationOutcome outcome) {
        if (outcome == null || outcome.getValueJson() == null) {
            return false;
        }
        try {
            JsonNode value = Json.mapper().readTree(outcome.getValueJson());
            JsonNode windows = value.get("windows");
            return windows != null && windows.isNumber() && windows.asLong() == 0
                    && !value.path("lateBreach").asBoolean();
        } catch (Exception unreadable) {
            return false;
        }
    }

    /**
     * The last judged window end, from the trigger state's value JSON: {@code
     * judgedThrough}, or {@code windowEnd} as states written before it was
     * kept had it. Without a trigger state, {@code null}: every window ending
     * after the save is judged. With one from before either was kept, its
     * window and two coverage allowances before that evaluation, so nothing
     * is skipped (and that evaluation judges nothing complete).
     */
    static Long previousEnd(TriggerState prior, long length, long allowance) {
        if (prior == null) {
            return null;
        }
        Instant judged = judgedThrough(prior);
        if (judged != null) {
            return judged.getEpochSecond();
        }
        if (prior.getLastEvaluatedTime() == null) {
            return null;
        }
        String stored = valueField(prior.getLastValueJson(), "windowSeconds");
        long window = stored != null && stored.matches("\\d+") ? Long.parseLong(stored) : length;
        return prior.getLastEvaluatedTime().getEpochSecond() - window - 2 * allowance;
    }

    private static Instant judgedThrough(TriggerState prior) {
        for (String field : new String[] {"judgedThrough", "windowEnd"}) {
            String text = valueField(prior.getLastValueJson(), field);
            if (text != null) {
                try {
                    return Instant.parse(text);
                } catch (Exception unreadable) {
                    // try the next field
                }
            }
        }
        return null;
    }

    /** A text field of a value JSON, or {@code null}. */
    private static String valueField(String valueJson, String field) {
        if (valueJson == null || valueJson.isBlank()) {
            return null;
        }
        try {
            JsonNode value = Json.mapper().readTree(valueJson);
            return value != null && value.hasNonNull(field) ? value.get(field).asText() : null;
        } catch (Exception unreadable) {
            return null;
        }
    }

    /**
     * Where the counted rows start: the window's start, or the monitor's last
     * save (its updated time, which a create sets too) when that is later.
     * Assumes the nodes' clocks agree with the one that served the save to
     * within a collector interval.
     */
    static Instant countedFrom(Monitor monitor, Instant from) {
        Instant saved = monitor.getUpdatedTime();
        return saved != null && saved.isAfter(from) ? saved : from;
    }

    /** The configured window, clamped to the current evaluator interval and sample retention. */
    static long windowSeconds(LogEventsConfig config, SentinelSettings settings) {
        long retention = settings.getSampleRetentionDays() * 86_400L;
        return Math.min(retention, Math.max(config.windowSeconds(), settings.getEvaluatorIntervalSeconds()));
    }

    /**
     * The newest lines in the window across all nodes, oldest first. Each
     * node's newest rows with lines hold its newest lines, so reading that
     * many rows per node with matches is enough. A line outside the window,
     * from a row that straddles its start or its end, is left out, and so
     * are the lines of a row the window doesn't count (a row without
     * per-second counts whose span the window doesn't hold).
     *
     * @param counted whether the window counts a row's lines
     */
    private static ArrayNode recentMatches(int monitorId, Map<String, Long> perNode, Instant start, Instant end,
            Instant from, Map<String, Instant> toByNode, Instant now, Predicate<MatchSample> counted) {
        List<JsonNode> lines = new ArrayList<>();
        for (Map.Entry<String, Long> node : perNode.entrySet()) {
            if (node.getValue() <= 0) {
                continue;
            }
            // Rows after the node's first row at or past the window's end hold no line of it.
            Instant to = toByNode.getOrDefault(node.getKey(), now);
            for (MatchSample sample : MatchSampleRepository.listRecentSamples(
                    monitorId, node.getKey(), from, to, LogMatchCounter.MAX_SAMPLES)) {
                if (!counted.test(sample)) {
                    continue;
                }
                try {
                    JsonNode stored = Json.mapper().readTree(sample.samplesJson());
                    if (stored != null && stored.isArray()) {
                        for (JsonNode line : stored) {
                            Instant time = lineTime(line);
                            if (!time.isBefore(start) && time.isBefore(end)) {
                                lines.add(line);
                            }
                        }
                    }
                } catch (Exception e) {
                    log.debug("Skipping unreadable matched lines in match sample {}", sample.id(), e);
                }
            }
        }
        // Stable, so lines with the same millisecond keep their stored order.
        lines.sort(Comparator.comparing(LogEventsEvaluator::lineTime));
        ArrayNode newest = Json.mapper().createArrayNode();
        lines.subList(Math.max(0, lines.size() - LogMatchCounter.MAX_SAMPLES), lines.size()).forEach(newest::add);
        return newest;
    }

    /** An unreadable time sorts first, so it is the first dropped. */
    private static Instant lineTime(JsonNode line) {
        try {
            return Instant.parse(line.path("time").asText());
        } catch (Exception e) {
            return Instant.MIN;
        }
    }
}
