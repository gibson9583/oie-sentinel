/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.evaluate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PrimitiveIterator;
import java.util.Set;
import java.util.function.Predicate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;
import org.openintegrationengine.plugins.sentinel.server.db.MatchSampleRepository;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.TriggerState;

/** Revisits windows that a recovering writer might have just pushed over the threshold. */
public final class LogLateCounts {
    private static final String ROWS = "countRowsThrough";

    private record Seen(long id, long coveredSecond, long indexedSecond) { }

    record Breach(LogWindowCount.Windows windows, long end) { }

    private final Map<String, Seen> prior = new HashMap<>();
    private final Map<String, Seen> current = new HashMap<>();
    private final boolean tracked;

    LogLateCounts(TriggerState state, Instant saved, long cutoff) {
        JsonNode value = state == null ? null : readValue(state.getLastValueJson());
        tracked = value != null && value.path(ROWS).isObject()
                && Objects.equals(value.path("savedAt").asText(null), saved == null ? null : saved.toString());
        if (tracked) {
            value.path(ROWS).fields().forEachRemaining(entry -> {
                JsonNode row = entry.getValue();
                if (row.isArray() && (row.size() == 2 || row.size() == 3)
                        && row.get(0).isIntegralNumber() && row.get(1).isIntegralNumber()) {
                    long covered = row.get(1).asLong();
                    long indexed = row.path(2).isIntegralNumber() ? row.get(2).asLong() : covered;
                    Seen seen = new Seen(row.get(0).asLong(), covered, indexed);
                    if (seen.indexedSecond() >= cutoff) {
                        prior.put(entry.getKey(), seen);
                    }
                }
            });
            current.putAll(prior);
        }
    }

    private static JsonNode readValue(String value) {
        if (value != null) {
            try {
                return Json.mapper().readTree(value);
            } catch (Exception unreadable) {
                // Older or unreadable values have no row baseline for replay.
            }
        }
        return null;
    }

    void observe(List<MatchSample> rows) {
        for (MatchSample row : rows) {
            if (row.id() == null) {
                continue;
            }
            Seen seen = current.get(row.nodeId());
            long indexed = row.sampleTime().getEpochSecond();
            if (seen == null || row.id() > seen.id()) {
                long indexedThrough = seen == null ? indexed : Math.max(indexed, seen.indexedSecond());
                current.put(row.nodeId(), new Seen(row.id(), row.coverageTime().getEpochSecond(), indexedThrough));
            } else if (indexed > seen.indexedSecond()) {
                // A lower id can still be retained after the latest flush was pruned.
                current.put(row.nodeId(), new Seen(seen.id(), seen.coveredSecond(), indexed));
            }
        }
    }

    void write(ObjectNode value, Set<String> active, long observed) {
        if (active != null) {
            for (String node : active) {
                Seen seen = current.get(node);
                if (seen == null || seen.id() == 0) {
                    // Remember a live writer even if no row has been observed since the save.
                    current.put(node, new Seen(0, observed, observed));
                }
            }
        }
        ObjectNode rows = value.putObject(ROWS);
        current.forEach((nodeId, seen) -> {
            var position = rows.putArray(nodeId).add(seen.id()).add(seen.coveredSecond());
            if (seen.indexedSecond() != seen.coveredSecond()) {
                position.add(seen.indexedSecond());
            }
        });
    }

    Breach find(Monitor monitor, List<MatchSample> rows, Instant from, Set<String> active, long through,
            long length, long countedFrom, long cutoff, Instant now, long allowance, int threshold,
            Predicate<MatchSample> currentDefinition) {
        if (!tracked || through <= cutoff) {
            return null;
        }
        Set<String> probe = writersToProbe(rows, from.getEpochSecond(), active);
        Instant floor = LogEventsEvaluator.countedFrom(monitor, Instant.ofEpochSecond(cutoff));
        List<MatchSample> backlogged = new ArrayList<>();
        if (floor.isBefore(from)) {
            for (String node : probe) {
                for (MatchSample row : MatchSampleRepository.listNewPositiveRows(monitor.getId(), floor, from,
                        node, seenId(prior, node))) {
                    // The main read includes its lower bound and the probe includes its upper bound.
                    if (row.sampleTime().isBefore(from) && currentDefinition.test(row)) {
                        backlogged.add(row);
                    }
                }
            }
        }
        observe(backlogged);

        long first = Math.max(countedFrom, cutoff);
        Set<Long> newlyTimed = new HashSet<>();
        long oldest = findLateRows(rows, through, first, newlyTimed);
        oldest = Math.min(oldest, findLateRows(backlogged, through, first, newlyTimed));
        if (newlyTimed.isEmpty()) {
            return null;
        }
        long firstEnd = oldest + 1;
        long queryStart = Math.max(cutoff, firstEnd - length - allowance);
        List<MatchSample> history = new ArrayList<>(rows);
        history.addAll(backlogged);
        if (queryStart < from.getEpochSecond()) {
            Set<Long> loaded = new HashSet<>();
            backlogged.forEach(row -> loaded.add(row.id()));
            List<MatchSample> older = MatchSampleRepository.listCountRows(monitor.getId(),
                    LogEventsEvaluator.countedFrom(monitor, Instant.ofEpochSecond(queryStart)), from);
            for (MatchSample row : older) {
                if (row.sampleTime().isBefore(from) && row.id() != null && !loaded.contains(row.id())
                        && currentDefinition.test(row)
                        && (row.id() <= seenId(current, row.nodeId())
                        || !current.containsKey(row.nodeId()) && !probe.contains(row.nodeId()))) {
                    history.add(row);
                }
            }
        }
        if (history.size() > rows.size()) {
            history.sort(Comparator.comparing(MatchSample::nodeId).thenComparing(MatchSample::coverageTime)
                    .thenComparing(MatchSample::id, Comparator.nullsFirst(Comparator.naturalOrder())));
        }
        LogWindowCount.Windows updated = LogWindowCount.judge(history, length, firstEnd, through, first, now, allowance);
        List<MatchSample> known = history.stream().filter(row -> !newlyTimed.contains(row.id())).toList();
        LogWindowCount.Windows before = LogWindowCount.judge(known, length, firstEnd, through, first, now, allowance);
        return newlyBreaching(before, updated, threshold);
    }

    private Set<String> writersToProbe(List<MatchSample> rows, long firstSecond, Set<String> active) {
        // A departed writer may already have committed its final flush outside this read.
        Set<String> probe = new HashSet<>(prior.keySet());
        if (active != null) {
            probe.addAll(active);
        }
        for (int i = 0; i < rows.size(); i++) {
            MatchSample row = rows.get(i);
            if (i > 0 && row.nodeId().equals(rows.get(i - 1).nodeId())) {
                continue;
            }
            Seen seen = prior.get(row.nodeId());
            if (seen != null && seen.id() > 0 && seen.coveredSecond() >= firstSecond) {
                probe.remove(row.nodeId());
            } else if (row.id() != null) {
                // A writer's first observed row or return to the normal range may follow an
                // unseen positive row that the backlog held outside the read.
                probe.add(row.nodeId());
            }
        }
        return probe;
    }

    private long findLateRows(List<MatchSample> rows, long through, long from, Set<Long> newlyTimed) {
        long oldest = Long.MAX_VALUE;
        for (MatchSample row : rows) {
            if (row.matchCount() > 0 && row.id() != null && row.id() > seenId(prior, row.nodeId())) {
                long second = LogCountRow.read(row, null, from, through).firstSecond();
                if (second != Long.MAX_VALUE) {
                    newlyTimed.add(row.id());
                    oldest = Math.min(oldest, second);
                }
            }
        }
        return oldest;
    }

    /** Details for alerts, without the row positions used to resume evaluation. */
    public static String alertDetails(String value) {
        if (value != null && value.contains("\"" + ROWS + "\"")) {
            if (readValue(value) instanceof ObjectNode object && object.remove(ROWS) != null) {
                return Json.write(object);
            }
        }
        return value;
    }

    private static long seenId(Map<String, Seen> seen, String node) {
        Seen row = seen.get(node);
        return row == null ? 0 : row.id();
    }

    private static Breach newlyBreaching(LogWindowCount.Windows before, LogWindowCount.Windows updated, int threshold) {
        PrimitiveIterator.OfLong oldEnds = before.pieceEnds();
        PrimitiveIterator.OfLong newEnds = updated.pieceEnds();
        long oldEnd = oldEnds.nextLong();
        long newEnd = newEnds.nextLong();
        long bestEnd = Long.MIN_VALUE;
        long bestCount = threshold;
        long end;
        do {
            end = Math.min(oldEnd, newEnd);
            long count = updated.count(end);
            if (count >= bestCount && before.count(end) < threshold) {
                bestEnd = end;
                bestCount = count;
            }
            if (end == oldEnd && oldEnds.hasNext()) {
                oldEnd = oldEnds.nextLong();
            }
            if (end == newEnd && newEnds.hasNext()) {
                newEnd = newEnds.nextLong();
            }
        } while (end < updated.lastEnd());
        return bestEnd == Long.MIN_VALUE ? null : new Breach(updated, bestEnd);
    }
}
