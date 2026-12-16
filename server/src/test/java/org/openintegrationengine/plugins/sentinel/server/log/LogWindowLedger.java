/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.log;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import com.fasterxml.jackson.databind.JsonNode;

import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;
import org.openintegrationengine.plugins.sentinel.server.util.Json;

/**
 * What one simulated node logged, counted, lost and wrote, kept apart from
 * the code under test: the truth {@link LogWindowSimulationTest} holds the
 * evaluator to. Times are epoch milliseconds.
 */
final class LogWindowLedger {

    /**
     * A written row: the sample as stored, when its insert became visible, its
     * lines, and when it counts as written: its flush's time when a backlog
     * held its own time back more than the margin, else its own time.
     */
    record Row(MatchSample sample, long visibleAt, List<Integer> lines, boolean legacy, long writtenAt) {
    }

    /** Lines in the order they were logged: time, row (-1 until written, -2 lost), counted time. */
    final List<long[]> lines = new ArrayList<>();
    /** Line indexes by line time. */
    final List<Integer> byTime = new ArrayList<>();
    /** Lines that reached the queue more than the margin late, which nothing could wait for. */
    final Set<Integer> pastMargin = new HashSet<>();
    final List<Row> rows = new ArrayList<>();
    final List<Long> saves = new ArrayList<>();

    /** Records a logged line. @return its index */
    int log(long time, boolean late) {
        int index = lines.size();
        lines.add(new long[] {time, -1, -1});
        byTime.add(firstAtOrAfter(time + 1), index);
        if (late) {
            pastMargin.add(index);
        }
        return index;
    }

    /** Why each lost line was lost. */
    final Map<Integer, String> lostBecause = new HashMap<>();

    /** The line was never counted: dropped, timed out, failed, missed, or counted under a replaced definition. */
    void lost(int line, String why) {
        lines.get(line)[1] = -2;
        lostBecause.put(line, why);
    }

    void counted(int line, long at) {
        lines.get(line)[2] = at;
    }

    void wrote(Row row) {
        for (int line : row.lines()) {
            lines.get(line)[1] = rows.size();
        }
        rows.add(row);
    }

    /** What the repository returns: rows visible at {@code now} with a time in {@code [from, to]}, oldest first. */
    List<MatchSample> visibleRows(Instant from, Instant to, long now) {
        List<MatchSample> visible = new ArrayList<>();
        for (Row row : rows) {
            Instant time = row.sample().sampleTime();
            if (row.visibleAt() <= now && !time.isBefore(from) && (to == null || !time.isAfter(to))) {
                visible.add(row.sample());
            }
        }
        visible.sort(Comparator.comparing(MatchSample::coverageTime));
        return visible;
    }

    /** The newest row visible at {@code now} stamped at or after {@code saved}, the last written of equals. */
    Row newestSince(long saved, long now) {
        Row newest = null;
        for (Row row : rows) {
            long time = row.sample().coverageTime().toEpochMilli();
            if (row.visibleAt() <= now && time >= saved
                    && (newest == null || time >= newest.sample().coverageTime().toEpochMilli())) {
                newest = row;
            }
        }
        return newest;
    }

    /**
     * Written lines counted in {@code [from, to)} (epoch seconds), visible
     * now, under the definition saved at {@code saved}: rows from the save
     * on, seconds from the save's second on. A line counts at its counted
     * second. The lines of a row without per-second counts count only when
     * the range holds the row's whole span (see {@link #spans}); each of
     * them must then have been counted inside that span.
     */
    long written(long from, long to, long saved, long now) {
        long since = Math.max(from * 1000, Math.floorDiv(saved, 1000L) * 1000);
        long written = 0;
        for (long[] line : lines) {
            if (line[1] < 0) {
                continue;
            }
            Row row = rows.get((int) line[1]);
            if (!row.legacy() && line[2] >= since && line[2] < to * 1000 && row.visibleAt() <= now
                    && row.sample().coverageTime().toEpochMilli() >= saved) {
                written++;
            }
        }
        for (Map.Entry<Integer, long[]> span : spans(saved, now).entrySet()) {
            long[] seconds = span.getValue();
            if (seconds[0] >= from && seconds[1] < to) {
                for (int line : rows.get(span.getKey()).lines()) {
                    long at = lines.get(line)[2];
                    if (at < seconds[0] * 1000 || at >= (seconds[1] + 1) * 1000) {
                        throw new AssertionError("a line counted at " + at + " is outside the span " + seconds[0]
                                + ".." + seconds[1] + " of the row that holds it");
                    }
                }
                written += rows.get(span.getKey()).lines().size();
            }
        }
        return written;
    }

    /**
     * Written lines newly covered in {@code [from, to)} (epoch seconds),
     * visible now, under the definition saved at {@code saved}: each line by
     * its counted second, and all the lines of a row without per-second
     * counts whose own second is in the range.
     *
     * @return all of them, and how many of those are in rows without per-second counts
     */
    long[] newlyCovered(long from, long to, long saved, long now) {
        long since = Math.max(from * 1000, Math.floorDiv(saved, 1000L) * 1000);
        long[] covered = new long[2];
        for (long[] line : lines) {
            if (line[1] < 0) {
                continue;
            }
            Row row = rows.get((int) line[1]);
            long rowTime = row.sample().coverageTime().toEpochMilli();
            if (row.visibleAt() > now || rowTime < saved) {
                continue;
            }
            long at = row.legacy() ? Math.floorDiv(rowTime, 1000L) * 1000 : line[2];
            if (at >= since && at < to * 1000) {
                covered[0]++;
                covered[1] += row.legacy() ? 1 : 0;
            }
        }
        return covered;
    }

    private long spansSaved = Long.MIN_VALUE;
    private long spansNow = Long.MIN_VALUE;
    private Map<Integer, long[]> spans = Map.of();

    /**
     * Each visible row without per-second counts, by its index, whose node's
     * previous row the evaluator reads (visible, from the save on): the first
     * and last second its lines can be in. The first is the previous row's
     * second; the last is the second of the latest of a second after the
     * row's time and the {@code until} and {@code written} it keeps.
     */
    Map<Integer, long[]> spans(long saved, long now) {
        if (saved == spansSaved && now == spansNow) {
            return spans;
        }
        List<Integer> visible = new ArrayList<>();
        for (int r = 0; r < rows.size(); r++) {
            if (rows.get(r).visibleAt() <= now && rows.get(r).sample().coverageTime().toEpochMilli() >= saved) {
                visible.add(r);
            }
        }
        visible.sort(Comparator.comparing((Integer r) -> rows.get(r).sample().coverageTime()).thenComparing(r -> r));
        Map<Integer, long[]> found = new HashMap<>();
        for (int k = 1; k < visible.size(); k++) {
            Row row = rows.get(visible.get(k));
            if (row.legacy() && !row.lines().isEmpty()) {
                found.put(visible.get(k), new long[] {
                        Math.floorDiv(rows.get(visible.get(k - 1)).sample().coverageTime().toEpochMilli(), 1000L),
                        spanEnd(row)});
            }
        }
        spansSaved = saved;
        spansNow = now;
        spans = found;
        return found;
    }

    /** The last second a row without per-second counts can hold a line in, from the row alone. */
    static long spanEnd(Row row) {
        long at = row.sample().coverageTime().toEpochMilli();
        return Math.floorDiv(Math.max(at + 1000, Math.max(stored(row, "until"), stored(row, "written"))), 1000L);
    }

    /** A number the row keeps among its per-second counts, or {@code Long.MIN_VALUE}. */
    private static long stored(Row row, String key) {
        String json = row.sample().secondCounts();
        JsonNode value = json == null ? null : read(json).get(key);
        return value == null ? Long.MIN_VALUE : value.asLong();
    }

    /**
     * Lines logged with their second in {@code [from, to)} (epoch seconds),
     * written or lost; not those that reached the queue more than the margin
     * late.
     */
    long logged(long from, long to) {
        long logged = 0;
        for (int i = firstAtOrAfter(from * 1000); i < byTime.size(); i++) {
            int line = byTime.get(i);
            if (lines.get(line)[0] >= to * 1000) {
                break;
            }
            if (!pastMargin.contains(line)) {
                logged++;
            }
        }
        return logged;
    }

    /**
     * Lines logged with their second in {@code [from, to)} (epoch seconds)
     * and never counted; not those that reached the queue more than the
     * margin late, which count at a later second.
     */
    long lost(long from, long to) {
        long lost = 0;
        for (int i = firstAtOrAfter(from * 1000); i < byTime.size(); i++) {
            int line = byTime.get(i);
            if (lines.get(line)[0] >= to * 1000) {
                break;
            }
            if (lines.get(line)[1] == -2 && !pastMargin.contains(line)) {
                lost++;
            }
        }
        return lost;
    }

    /** The first save at or after {@code millis}, or {@code Long.MAX_VALUE}. */
    long saveAfter(long millis) {
        for (long save : saves) {
            if (save >= millis) {
                return save;
            }
        }
        return Long.MAX_VALUE;
    }

    /** Position in {@link #byTime} of the first line at or after {@code millis}. */
    int firstAtOrAfter(long millis) {
        int low = 0;
        int high = byTime.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (lines.get(byTime.get(middle))[0] < millis) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low;
    }

    /** The rows visible now, relative to {@code start}, for a failure message. */
    String visible(long now, long start) {
        StringBuilder text = new StringBuilder("Visible rows (time, count, seconds, complete):");
        for (Row row : rows) {
            if (row.visibleAt() <= now) {
                text.append(" [").append(row.sample().coverageTime().toEpochMilli() - start).append(", ")
                        .append(row.sample().matchCount()).append(", ").append(row.sample().secondCounts())
                        .append(", ").append(row.sample().complete()).append(']');
            }
        }
        return text.toString();
    }

    /** The lines logged in {@code [from, to)} (epoch seconds), relative to {@code start}, for a failure message. */
    String linesIn(long from, long to, long start) {
        StringBuilder text = new StringBuilder("Lines logged (time, row or why it was lost, counted at):");
        for (int i = firstAtOrAfter(from * 1000); i < byTime.size(); i++) {
            long[] line = lines.get(byTime.get(i));
            if (line[0] >= to * 1000) {
                break;
            }
            text.append(" [").append(line[0] - start).append(", ")
                    .append(line[1] == -2 ? lostBecause.get(byTime.get(i)) : String.valueOf(line[1])).append(", ")
                    .append(line[2] < 0 ? -1 : line[2] - start).append(']');
        }
        return text.toString();
    }

    /** A row's per-second counts as this test reads them: every key but {@code until}. */
    static TreeMap<Long, Long> seconds(MatchSample sample) {
        TreeMap<Long, Long> seconds = new TreeMap<>();
        if (sample.secondCounts() != null) {
            for (Iterator<Map.Entry<String, JsonNode>> fields = read(sample.secondCounts()).fields(); fields.hasNext(); ) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (!field.getKey().equals("until") && !field.getKey().equals("written")
                        && !field.getKey().equals(MatchSample.DEFINITION)
                        && !field.getKey().equals(MatchSample.COVERED_THROUGH)) {
                    seconds.put(Long.parseLong(field.getKey()), field.getValue().asLong());
                }
            }
        }
        return seconds;
    }

    static JsonNode read(String json) {
        try {
            return Json.mapper().readTree(json);
        } catch (Exception e) {
            throw new AssertionError(json, e);
        }
    }
}
