/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.evaluate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.PrimitiveIterator;
import java.util.TreeMap;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;
import org.openintegrationengine.plugins.sentinel.server.log.LogMatchFlushJob;
import org.openintegrationengine.plugins.sentinel.server.log.LogPipeline;

/**
 * What a Log monitor's count rows say about its windows. A window is named
 * by the second it ends: the window ending at {@code E} is the seconds from
 * {@code E - W} up to but not including {@code E}. This counts and judges
 * every window ending in a range in one pass, from per-second sums, so the
 * cost is the seconds and rows read, however many windows.
 *
 * <p>A row counts what its node matched since that node's previous row. Its
 * time is where the node's counting had reached: every line logged before it
 * is in that row or an earlier one. Rows carry their count per second of the
 * lines' own time, so a line counts in exactly the windows holding its
 * second, however late its row was written. A row without per-second counts
 * (one whose lines fall in more than {@code LogMatchCounter.MAX_SECONDS}
 * seconds after long failed writes) counts its lines at its own second, and
 * every window that could hold one of them is incomplete: from its node's
 * previous row to the latest of the moment its flush had drained, which it
 * keeps as {@code until} (every line it holds had been matched by then), the
 * second after its own time, and, when a backlog held its time back, when it
 * was written.</p>
 *
 * <p>A window is <b>complete</b>, so a low count is evidence, when every node
 * with rows read watched all of it: no stretch of the window lies before the
 * node's first row read, or between two of its rows written more than the
 * coverage allowance apart, and the node's newest row was written within the
 * allowance of now;
 * and no row whose count may be missing lines (an incomplete row) could have
 * lost a line inside it. Such a row could have lost lines from its node's
 * previous row up to the moment its flush took its completeness, which it
 * keeps as {@code until} among its per-second counts: a line dropped or
 * missed then can be newer than the row's time, which is only where counting
 * had reached.</p>
 */
final class LogWindowCount {

    /**
     * Reads count rows' JSON without Jackson's shared table of field names.
     * Every per-second key is a new name, and with that table each row's
     * parse copied it: about 2,400 bytes a key, against about 130 without it
     * (measured on rows of 30 keys, Jackson 2.14.3). The names themselves
     * are read the same either way.
     */
    private static final ObjectMapper COUNT_ROWS = new ObjectMapper(
            JsonFactory.builder().disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES).build());

    private LogWindowCount() {
    }

    /**
     * The newest second every counting node has covered: the oldest of the
     * reporting nodes' newest rows. A node is reporting while its newest row
     * was written within the coverage allowance of now; with a matcher
     * backlog its rows are written on time though their time, where counting
     * has reached, lags, and the end waits for it. A node that has stopped
     * writing doesn't hold the end back; it makes the windows incomplete
     * instead.
     *
     * @param rows a monitor's count rows up to now, ordered by node and then time
     * @return {@code null} when no node is reporting, so nothing new is covered
     */
    static Instant end(List<MatchSample> rows, Instant now, int collectorSeconds) {
        long reporting = now.minusSeconds(LogEventsEvaluator.COVERAGE_INTERVALS * (long) collectorSeconds).toEpochMilli();
        Instant end = null;
        for (int i = 0; i < rows.size(); i++) {
            MatchSample row = rows.get(i);
            boolean newestOfNode = i + 1 == rows.size() || !rows.get(i + 1).nodeId().equals(row.nodeId());
            if (newestOfNode && writtenAt(row) >= reporting && (end == null || row.sampleTime().isBefore(end))) {
                end = row.sampleTime();
            }
        }
        return end != null && end.isAfter(now) ? now : end;
    }

    /**
     * Counts and judges every window ending from {@code firstEnd} through
     * {@code lastEnd} (epoch seconds), each {@code length} seconds long.
     *
     * @param rows      the monitor's count rows, ordered by node and then time,
     *                  read from the allowance before the first window's start
     *                  (or the save)
     * @param first     the save's second; seconds before it count nothing
     * @param allowance the coverage allowance in seconds, two collector intervals
     */
    static Windows judge(List<MatchSample> rows, long length, long firstEnd, long lastEnd, long first, Instant now,
            long allowance) {
        return new Windows(rows, length, firstEnd, lastEnd, first, now, allowance);
    }

    /**
     * Every window ending from {@code firstEnd} through {@code lastEnd}, kept
     * as each node's counted seconds and the uncovered stretches the rows
     * hold, in primitive arrays, so its size follows the rows and their
     * seconds, not the window's length: about 16 bytes a counted second.
     */
    static final class Windows {
        private final List<MatchSample> rows;
        private final long length;
        private final long firstEnd;
        private final long lastEnd;
        private final long first;
        private final long start;
        /** Each node's lines by second, in the order the rows list the nodes. */
        private final List<LogWindowNodeCounts> nodes = new ArrayList<>();
        /** Stretches of seconds no row covers or that may hold a lost line: merged, ascending, inclusive. */
        private final long[] uncoveredFrom;
        private final long[] uncoveredTo;
        private final boolean everyNodeWriting;

        private Windows(List<MatchSample> rows, long length, long firstEnd, long lastEnd, long first, Instant now,
                long allowance) {
            this.rows = rows;
            this.length = length;
            this.firstEnd = firstEnd;
            this.lastEnd = lastEnd;
            this.first = first;
            this.start = firstEnd - length;
            long counted = Math.max(start, first);
            List<long[]> uncovered = new ArrayList<>();
            boolean writing = !rows.isEmpty();
            long allowanceMillis = allowance * 1000L;
            long writingSince = now.toEpochMilli() - allowanceMillis;
            LogWindowNodeCounts node = null;
            long previousWritten = 0;
            // Each row's JSON is read once, here. A node's rows are listed together.
            for (int i = 0; i < rows.size(); i++) {
                MatchSample row = rows.get(i);
                boolean firstOfNode = i == 0 || !rows.get(i - 1).nodeId().equals(row.nodeId());
                MatchSample previous = firstOfNode ? null : rows.get(i - 1);
                MatchSample after = i + 1 < rows.size() && rows.get(i + 1).nodeId().equals(row.nodeId())
                        ? rows.get(i + 1) : null;
                if (firstOfNode) {
                    node = new LogWindowNodeCounts(row.nodeId(), pairsAtMost(rows, i));
                    nodes.add(node);
                }
                long at = row.sampleTime().toEpochMilli();
                Stored stored = Stored.read(row, node, counted, lastEnd);
                long written = stored.writtenAt(row);
                long since = previous == null ? start : floorSecond(previous.sampleTime().toEpochMilli());
                if (previous == null) {
                    uncovered.add(new long[] {start, ceilSecond(at) - 1}); // before the node's first row read
                } else if (written - previousWritten > allowanceMillis) {
                    uncovered.add(new long[] {since, ceilSecond(at) - 1}); // the node wrote nothing for a while
                }
                if (after == null && written < writingSince) {
                    writing = false; // a node that stopped writing
                }
                if (!row.complete()) {
                    // A line it lost was logged after the node's previous row and no later than the row says.
                    uncovered.add(new long[] {since, floorSecond(Math.max(at, stored.lostUntil(row, after)))});
                }
                if (!stored.hasSeconds() && row.matchCount() > 0) {
                    // Its lines' own seconds weren't kept (more than a row keeps, after a long write
                    // outage): they count at the row's own second, and every window that could hold
                    // one is incomplete, up to the drain of the row's flush (see the class comment).
                    long second = floorSecond(at);
                    if (second >= counted && second < lastEnd) {
                        node.add(second, row.matchCount());
                    }
                    long drained = Math.max(at + LogPipeline.APPENDER_MARGIN_MILLIS, written);
                    if (stored.until() != null) {
                        drained = Math.max(drained, stored.until());
                    }
                    uncovered.add(new long[] {since, floorSecond(drained)});
                }
                previousWritten = written;
                if (after == null) {
                    node.finish();
                }
            }
            this.everyNodeWriting = writing;
            List<long[]> merged = merge(uncovered, start, lastEnd - 1);
            this.uncoveredFrom = new long[merged.size()];
            this.uncoveredTo = new long[merged.size()];
            for (int i = 0; i < merged.size(); i++) {
                uncoveredFrom[i] = merged.get(i)[0];
                uncoveredTo[i] = merged.get(i)[1];
            }
        }

        /** Clips the stretches to the seconds read and merges those that touch. */
        private static List<long[]> merge(List<long[]> stretches, long from, long to) {
            List<long[]> clipped = new ArrayList<>();
            for (long[] stretch : stretches) {
                long lo = Math.max(stretch[0], from);
                long hi = Math.min(stretch[1], to);
                if (lo <= hi) {
                    clipped.add(new long[] {lo, hi});
                }
            }
            clipped.sort((x, y) -> Long.compare(x[0], y[0]));
            List<long[]> merged = new ArrayList<>();
            for (long[] stretch : clipped) {
                long[] last = merged.isEmpty() ? null : merged.get(merged.size() - 1);
                if (last != null && stretch[0] <= last[1] + 1) {
                    last[1] = Math.max(last[1], stretch[1]);
                } else {
                    merged.add(stretch);
                }
            }
            return merged;
        }

        long firstEnd() {
            return firstEnd;
        }

        long lastEnd() {
            return lastEnd;
        }

        /** The lines counted in the window ending at {@code end}. */
        long count(long end) {
            return linesBetween(end - length, end);
        }

        /** Whether the window ending at {@code end} was watched throughout and lost no line. */
        boolean complete(long end) {
            if (!everyNodeWriting) {
                return false;
            }
            // The first stretch ending at or after the window's first second must start after its last.
            int i = firstAtOrAfter(uncoveredTo, uncoveredTo.length, end - length);
            return i == uncoveredTo.length || uncoveredFrom[i] > end - 1;
        }

        /** The lines counted in the seconds from {@code from} up to {@code to}, by their own second. */
        long linesBetween(long from, long to) {
            long lines = 0;
            for (LogWindowNodeCounts node : nodes) {
                lines += node.linesBetween(from, to);
            }
            return lines;
        }

        /**
         * The window ends from {@code firstEnd} through {@code lastEnd}, cut
         * where a window's count or completeness can change: the last end of
         * each piece, ascending, and every window of a piece has the same count
         * and the same completeness. One bit per window end marks the cuts,
         * and the ends are read from the bits as they are asked for.
         */
        PrimitiveIterator.OfLong pieceEnds() {
            BitSet cuts = new BitSet(Math.toIntExact(lastEnd - firstEnd + 1)); // bit k: a piece starts at firstEnd + k
            cuts.set(0);
            for (LogWindowNodeCounts node : nodes) {
                for (int k = 0; k < node.size(); k++) {
                    cut(cuts, node.second(k) + 1);           // the first window holding it
                    cut(cuts, node.second(k) + length + 1);  // the first window past it
                }
            }
            for (int i = 0; i < uncoveredFrom.length; i++) {
                cut(cuts, uncoveredFrom[i] + 1);
                cut(cuts, uncoveredTo[i] + length + 1);
            }
            return new PrimitiveIterator.OfLong() {
                /** The next piece's first end, as a bit; {@code -1} once the last piece is next. */
                private int next = cuts.nextSetBit(1);
                private boolean done;

                @Override
                public boolean hasNext() {
                    return !done;
                }

                @Override
                public long nextLong() {
                    if (done) {
                        throw new NoSuchElementException();
                    }
                    if (next < 0) {
                        done = true;
                        return lastEnd;
                    }
                    long end = firstEnd + next - 1;
                    next = cuts.nextSetBit(next + 1);
                    return end;
                }
            };
        }

        private void cut(BitSet cuts, long end) {
            if (end > firstEnd && end <= lastEnd) {
                cuts.set((int) (end - firstEnd));
            }
        }

        /** The window ending at {@code end}, by node, for the alert's details. */
        Map<String, Long> perNode(long end) {
            Map<String, Long> perNode = new TreeMap<>();
            long from = Math.max(end - length, first);
            for (LogWindowNodeCounts node : nodes) {
                perNode.merge(node.nodeId(), node.linesBetween(from, end), Long::sum);
            }
            return perNode;
        }

        /**
         * Each node's newest time that a row holding a line of the window
         * ending at {@code end} can have: its first row at or after the end,
         * since a later row's lines all come after that one.
         */
        Map<String, Instant> rowsHoldingTheWindowEndBy(long end) {
            Map<String, Instant> to = new TreeMap<>();
            Instant windowEnd = Instant.ofEpochSecond(end);
            for (MatchSample row : rows) {
                Instant reached = to.get(row.nodeId());
                if (reached == null || reached.isBefore(windowEnd)) {
                    to.put(row.nodeId(), row.sampleTime());
                }
            }
            return to;
        }
    }

    /**
     * The most (second, lines) pairs the node whose rows start at {@code i}
     * can add: per row, one per field of its stored JSON (each field has a
     * colon) or the one a row without per-second counts adds. Read from the
     * text without parsing it.
     */
    private static int pairsAtMost(List<MatchSample> rows, int i) {
        String nodeId = rows.get(i).nodeId();
        long pairs = 0;
        for (int j = i; j < rows.size() && rows.get(j).nodeId().equals(nodeId); j++) {
            String json = rows.get(j).secondCounts();
            pairs++;
            for (int c = 0; json != null && c < json.length(); c++) {
                if (json.charAt(c) == ':') {
                    pairs++;
                }
            }
        }
        return (int) Math.min(pairs, Integer.MAX_VALUE - 8);
    }

    /**
     * What a row's stored JSON says, read once: whether it holds per-second
     * counts that add up to its count (those in range go straight into its
     * node's counts), its {@code until} and its {@code written}. The keys
     * {@code until} and {@code written} are not seconds.
     */
    private record Stored(boolean hasSeconds, Long until, Long written) {
        private static final Stored NONE = new Stored(false, null, null);

        /** @param node where the per-second counts from {@code from} up to {@code to} go, or {@code null} */
        static Stored read(MatchSample row, LogWindowNodeCounts node, long from, long to) {
            if (row.secondCounts() == null || row.secondCounts().isBlank()) {
                return NONE;
            }
            JsonNode stored;
            try {
                stored = COUNT_ROWS.readTree(row.secondCounts());
            } catch (Exception unreadable) {
                return NONE;
            }
            if (stored == null || !stored.isObject()) {
                return NONE;
            }
            Long until = longValue(stored.get(LogMatchFlushJob.UNTIL));
            Long written = longValue(stored.get(LogMatchFlushJob.WRITTEN));
            int mark = node == null ? 0 : node.size();
            long total = 0L;
            boolean seconds = true;
            for (Iterator<Map.Entry<String, JsonNode>> fields = stored.fields(); fields.hasNext(); ) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (LogMatchFlushJob.UNTIL.equals(field.getKey()) || LogMatchFlushJob.WRITTEN.equals(field.getKey())) {
                    continue;
                }
                long second;
                try {
                    second = Long.parseLong(field.getKey());
                } catch (NumberFormatException notASecond) {
                    seconds = false;
                    break;
                }
                long matches = field.getValue().asLong();
                total += matches;
                if (node != null && second >= from && second < to) {
                    node.add(second, matches);
                }
            }
            seconds &= total == row.matchCount();
            if (!seconds && node != null) {
                node.truncate(mark);
            }
            return new Stored(seconds, until, written);
        }

        private static Long longValue(JsonNode value) {
            return value != null && value.canConvertToLong() ? value.asLong() : null;
        }

        /**
         * When the row was written, in epoch milliseconds: its {@code written},
         * kept when a matcher backlog held its time back, or else its time,
         * which is then within a second of the write.
         */
        long writtenAt(MatchSample row) {
            long at = row.sampleTime().toEpochMilli();
            return written != null ? Math.max(written, at) : at;
        }

        /**
         * The latest moment, in epoch milliseconds, a line an incomplete row
         * is missing could have been logged: its {@code until}, or, for a row
         * written before that was kept, the node's next row's time (its own
         * when newest).
         */
        long lostUntil(MatchSample row, MatchSample after) {
            return until != null ? until : (after != null ? after : row).sampleTime().toEpochMilli();
        }
    }

    /** When a row was written, in epoch milliseconds; see {@link Stored#writtenAt}. */
    static long writtenAt(MatchSample row) {
        return Stored.read(row, null, 0, 0).writtenAt(row);
    }

    /** Index of the first of the first {@code size} values at or after {@code x}, in an ascending array. */
    static int firstAtOrAfter(long[] values, int size, long x) {
        int low = 0;
        int high = size;
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (values[middle] < x) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low;
    }

    private static long floorSecond(long millis) {
        return Math.floorDiv(millis, 1000L);
    }

    private static long ceilSecond(long millis) {
        return -Math.floorDiv(-millis, 1000L);
    }
}
