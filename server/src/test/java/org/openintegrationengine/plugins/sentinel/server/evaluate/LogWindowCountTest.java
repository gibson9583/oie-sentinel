/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.evaluate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.PrimitiveIterator;
import java.util.Random;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;

import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;
import org.openintegrationengine.plugins.sentinel.server.util.Json;

/** How LogWindowCount counts and judges windows, without a database. */
class LogWindowCountTest {

    private static final Instant T = Instant.ofEpochSecond(1_000);
    private static final long A = 60;

    private static volatile long read;

    /**
     * Back-to-back flushes: the second row's time, a second before its flush,
     * falls before a line the first row holds. The line still counts in the
     * windows holding its own second.
     */
    @Test
    void aLineCountsByItsOwnSecondWhereverItsNextRowFalls() {
        List<MatchSample> rows = List.of(
                row(T.minusSeconds(30), 0, null),
                row(T.minusMillis(50), 1, "{\"1000\":1}"),
                row(T, 0, null),
                row(T.plusMillis(29_900), 0, null));
        LogWindowCount.Windows windows = LogWindowCount.judge(rows, 29, 1_029, 1_029, Long.MIN_VALUE,
                T.plusSeconds(30), A);
        assertEquals(1, windows.count(1_029), "the line logged at 1000.3 s is in [1000, 1029)");
    }

    /**
     * A row without per-second counts says only that its lines are in its
     * span: from its node's previous row's second through a second after its
     * own time. A window holding the whole span counts all of them and stays
     * complete; one overlapping it without holding it counts none and is
     * incomplete.
     */
    @Test
    void aRowWithoutPerSecondCountsCountsOnlyInWindowsHoldingItsWholeSpan() {
        List<MatchSample> rows = rowsAround(row(T.plusSeconds(10), 2, null)); // span [970, 1011]
        LogWindowCount.Windows minute = LogWindowCount.judge(rows, 60, 1_011, 1_072, Long.MIN_VALUE,
                T.plusSeconds(81), A);
        assertEquals(0, minute.count(1_011), "[951, 1011) misses second 1011");
        assertFalse(minute.complete(1_011));
        for (long end : new long[] {1_012, 1_030}) {
            assertEquals(2, minute.count(end), "[" + (end - 60) + ", " + end + ") holds the span");
            assertTrue(minute.complete(end), "[" + (end - 60) + ", " + end + ") holds the span");
        }
        assertEquals(0, minute.count(1_031), "[971, 1031) misses second 970");
        assertFalse(minute.complete(1_031));
        assertEquals(0, minute.count(1_071));
        assertFalse(minute.complete(1_071), "[1011, 1071) still overlaps it");
        assertTrue(minute.complete(1_072), "[1012, 1072) is past it");

        // The review's case: a window shorter than the span never counts its lines.
        LogWindowCount.Windows short25 = LogWindowCount.judge(rows, 25, 1_011, 1_037, Long.MIN_VALUE,
                T.plusSeconds(81), A);
        for (long end = 1_011; end <= 1_036; end++) {
            assertEquals(0, short25.count(end), "window ending " + end);
            assertFalse(short25.complete(end), "window ending " + end);
        }
        assertTrue(short25.complete(1_037), "[1012, 1037) is past it");
    }

    /**
     * A row a backlog held back says when it was written, and without
     * per-second counts its lines can be as new as that.
     */
    @Test
    void aBackloggedRowWithoutPerSecondCountsSpansUpToWhenItWasWritten() {
        String written = "{\"written\":" + T.plusMillis(15_200).toEpochMilli() + "}";
        LogWindowCount.Windows windows = LogWindowCount.judge(rowsAround(row(T.plusMillis(10_400), 2, written)), 60,
                1_011, 1_045, Long.MIN_VALUE, T.plusSeconds(81), A);
        assertEquals(0, windows.count(1_015), "[955, 1015) misses second 1015");
        assertFalse(windows.complete(1_015));
        assertEquals(2, windows.count(1_016), "[956, 1016) holds [970, 1015]");
        assertTrue(windows.complete(1_016));
    }

    /**
     * A row without per-second counts keeps when its flush drained, as
     * {@code until}, and its lines can be as new as that.
     */
    @Test
    void aRowWithoutPerSecondCountsSpansUpToWhenItsFlushDrained() {
        String until = "{\"until\":" + T.plusMillis(12_500).toEpochMilli() + "}";
        LogWindowCount.Windows windows = LogWindowCount.judge(rowsAround(row(T.plusMillis(9_950), 2, until)), 60,
                1_011, 1_045, Long.MIN_VALUE, T.plusSeconds(81), A);
        assertEquals(0, windows.count(1_012), "[952, 1012) misses second 1012");
        assertFalse(windows.complete(1_012));
        assertEquals(2, windows.count(1_013), "[953, 1013) holds [970, 1012]");
        assertTrue(windows.complete(1_013));
    }

    /**
     * Without its node's previous row read, or with that row before the save,
     * a row without per-second counts can't be shown inside any window: no
     * window counts its lines, and every window up to its span's end is
     * incomplete.
     */
    @Test
    void aRowWithoutPerSecondCountsWhoseSpanStartIsUnknownCountsNowhere() {
        List<MatchSample> first = List.of(row(T.plusSeconds(10), 2, null), row(T.plusSeconds(20), 0, null),
                row(T.plusSeconds(40), 0, null), row(T.plusSeconds(70), 0, null), row(T.plusSeconds(80), 0, null));
        LogWindowCount.Windows unread = LogWindowCount.judge(first, 60, 1_011, 1_072, Long.MIN_VALUE,
                T.plusSeconds(81), A);
        LogWindowCount.Windows unsaved = LogWindowCount.judge(rowsAround(row(T.plusSeconds(10), 2, null)), 60,
                1_011, 1_072, 980, T.plusSeconds(81), A);
        for (LogWindowCount.Windows windows : List.of(unread, unsaved)) {
            for (long end = 1_011; end <= 1_071; end++) {
                assertEquals(0, windows.count(end), "window ending " + end);
                assertFalse(windows.complete(end), "window ending " + end);
            }
            assertTrue(windows.complete(1_072), "[1012, 1072) is past it");
        }
    }

    /** Rows every 30 to 40 seconds from 900 to 1080, with this one between those at 970 and 1020. */
    private static List<MatchSample> rowsAround(MatchSample middle) {
        return List.of(row(T.minusSeconds(100), 0, null), row(T.minusSeconds(70), 0, null),
                row(T.minusSeconds(30), 0, null), middle, row(T.plusSeconds(20), 0, null),
                row(T.plusSeconds(50), 0, null), row(T.plusSeconds(80), 0, null));
    }

    /**
     * A flush took its time where counting had reached, then lost a line
     * logged after that, before it drained and took its completeness. The
     * row's {@code until} says when that was, and every window overlapping
     * the time up to it is incomplete, not only those up to the row's time.
     */
    @Test
    void anIncompleteRowTaintsTheWindowsUpToWhenItsLossWasTaken() {
        List<MatchSample> rows = List.of(
                row(T.minusSeconds(30), 0, null),
                new MatchSample(null, "node-a", 1, null, T, 0, null, false,
                        "{\"until\":" + T.plusMillis(4_500).toEpochMilli() + "}"),
                row(T.plusSeconds(30), 0, null),
                row(T.plusSeconds(60), 0, null));
        LogWindowCount.Windows windows = LogWindowCount.judge(rows, 10, 1_011, 1_015, Long.MIN_VALUE,
                T.plusSeconds(61), A);
        assertFalse(windows.complete(1_011), "[1001, 1011) holds the time between the row and its until");
        assertFalse(windows.complete(1_014), "[1004, 1014) holds the second of the until");
        assertTrue(windows.complete(1_015), "[1005, 1015) starts after it");
    }

    /** A row written before {@code until} was kept could have lost lines up to its node's next row. */
    @Test
    void anIncompleteRowWithoutUntilTaintsUpToItsNodesNextRow() {
        List<MatchSample> rows = List.of(
                row(T.minusSeconds(30), 0, null),
                new MatchSample(null, "node-a", 1, null, T, 0, null, false, null),
                row(T.plusSeconds(20), 0, null),
                row(T.plusSeconds(50), 0, null));
        LogWindowCount.Windows windows = LogWindowCount.judge(rows, 10, 1_020, 1_031, Long.MIN_VALUE,
                T.plusSeconds(51), A);
        assertFalse(windows.complete(1_020), "[1010, 1020) is after the row's time, before the next row");
        assertFalse(windows.complete(1_030), "[1020, 1030) holds the next row's second");
        assertTrue(windows.complete(1_031), "[1021, 1031) starts after it");
    }

    /**
     * The review's case: judging allocated arrays sized by the window and the
     * catch-up, about 24 bytes a second, so a 90-day window took near 190 MB
     * a tick. Over the same rows and the same day of windows, a 90-day window
     * now allocates about what a 1-day window does: memory follows the rows.
     */
    @Test
    void aNinetyDayWindowAllocatesForItsRowsNotItsSeconds() {
        long day = 86_400;
        List<MatchSample> rows = new ArrayList<>();
        for (long at = 1_000 - 90 * day - 600; at <= 1_000 + day; at += 6 * 3_600) {
            rows.add(row(Instant.ofEpochSecond(at), 1, "{\"" + (at - 1) + "\":1}"));
        }
        judgeAll(rows, day); // warm up, so class loading isn't counted
        long oneDay = judgeAll(rows, day);
        long ninetyDays = judgeAll(rows, 90 * day);
        assertTrue(ninetyDays < 2 * oneDay + 4_000_000L, "a 1-day window allocated " + oneDay
                + " bytes, a 90-day one " + ninetyDays);
    }

    /** Judges a day of windows of this length and every piece of them; returns the bytes it allocated. */
    private static long judgeAll(List<MatchSample> rows, long length) {
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long before = threads.getThreadAllocatedBytes(Thread.currentThread().getId());
        LogWindowCount.Windows windows = LogWindowCount.judge(rows, length, 1_000, 1_000 + 86_400, Long.MIN_VALUE,
                Instant.ofEpochSecond(1_000 + 86_400), A * 400);
        for (PrimitiveIterator.OfLong ends = windows.pieceEnds(); ends.hasNext(); ) {
            long end = ends.nextLong();
            windows.count(end);
            windows.complete(end);
        }
        return threads.getThreadAllocatedBytes(Thread.currentThread().getId()) - before;
    }

    /**
     * The review's case: counting kept a boxed map entry per counted second,
     * about 70 to 90 bytes each, so a long window with a match in most
     * seconds took more than the 24 bytes a second read that the arrays
     * before it took; and each row's JSON was parsed up to three times, each
     * time copying Jackson's shared table of field names. Beyond reading
     * each row's JSON once, judging now allocates about 16 bytes a counted
     * second when dense, and about what the rows hold when sparse.
     *
     * <p>Measured with this test run alone (JDK 17, Jackson 2.14.3). Dense,
     * two days read: 25.2 MB in all, 3.1 MB beyond reading the rows (18 bytes
     * a second read; the old arrays took 24); the code before, 1,268 MB and
     * 857 MB. Sparse, a 90-day window: 356 KB in all, 35 KB beyond reading
     * (the old arrays would take 189 MB); the code before, 1.1 MB and 825 KB.
     * Inside the whole suite the figures beyond reading came out up to about
     * 0.3 MB higher.</p>
     */
    @Test
    void judgingAllocatesLessThanTheOldArraysWhenDenseAndFollowsTheRowsWhenSparse() {
        long day = 86_400;
        // Dense: a match every second for two days, a row every 30 seconds; a day's window judged over a day.
        List<MatchSample> dense = new ArrayList<>();
        for (long at = 1_000 - day; at <= 1_000 + day; at += 30) {
            StringBuilder json = new StringBuilder("{");
            for (long second = at - 30; second < at; second++) {
                json.append(json.length() > 1 ? "," : "").append('"').append(second).append("\":1");
            }
            dense.add(row(Instant.ofEpochSecond(at), 30, json.append('}').toString()));
        }
        long[] denseBytes = judgingBytes(dense, day);
        long denseRead = 2 * day; // the seconds read: the window before the first end, and the day of ends

        // Sparse: a line every 6 hours, a 90-day window judged over a day.
        List<MatchSample> sparse = new ArrayList<>();
        for (long at = 1_000 - 90 * day - 600; at <= 1_000 + day; at += 6 * 3_600) {
            sparse.add(row(Instant.ofEpochSecond(at), 1, "{\"" + (at - 1) + "\":1}"));
        }
        long[] sparseBytes = judgingBytes(sparse, 90 * day);
        long sparseRead = 91 * day;

        String measured = String.format("dense: %d bytes in all, %d beyond reading the rows' JSON (%.1f a second "
                + "read; the old arrays: 24); sparse: %d in all, %d beyond reading (the old arrays: %d)",
                denseBytes[0], denseBytes[0] - denseBytes[1], (denseBytes[0] - denseBytes[1]) / (double) denseRead,
                sparseBytes[0], sparseBytes[0] - sparseBytes[1], 24 * sparseRead);
        System.out.println("LogWindowCount memory, " + measured);
        assertTrue(denseBytes[0] - denseBytes[1] < 24 * denseRead, measured);
        assertTrue(sparseBytes[0] - sparseBytes[1] < 1_000_000, measured);
        // Reading with Jackson's shared table of field names took about 2,400 bytes a second here.
        assertTrue(denseBytes[0] < 400 * denseRead, measured);
    }

    /**
     * Bytes this thread allocates judging a day of windows of this length,
     * every piece and the alert's details, and bytes it allocates reading each
     * row's JSON once, as judging does.
     */
    private static long[] judgingBytes(List<MatchSample> rows, long length) {
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long thread = Thread.currentThread().getId();
        long[] bytes = new long[2];
        for (int pass = 0; pass < 2; pass++) { // the first warms up, so class loading isn't counted
            long before = threads.getThreadAllocatedBytes(thread);
            LogWindowCount.Windows windows = LogWindowCount.judge(rows, length, 1_000, 1_000 + 86_400,
                    Long.MIN_VALUE, Instant.ofEpochSecond(1_000 + 86_400), A * 400);
            for (PrimitiveIterator.OfLong ends = windows.pieceEnds(); ends.hasNext(); ) {
                long end = ends.nextLong();
                windows.count(end);
                windows.complete(end);
            }
            windows.perNode(1_000 + 86_400);
            bytes[0] = threads.getThreadAllocatedBytes(thread) - before;
            before = threads.getThreadAllocatedBytes(thread);
            long sum = 0;
            for (MatchSample row : rows) {
                sum += LogWindowCount.writtenAt(row); // the same read of the row's JSON, keeping no counts
            }
            bytes[1] = threads.getThreadAllocatedBytes(thread) - before;
            read = sum; // kept, so the reads aren't optimized away
        }
        return bytes;
    }

    /**
     * The review's case: with a matcher backlog a row's time stays where
     * counting reached, so the node's newest row looked older than two
     * collector intervals and its windows stopped being judged as covered.
     * A row the backlog held back says when it was written.
     */
    @Test
    void aRowABacklogHeldBackStillShowsTheNodeWriting() {
        Instant now = T.plusSeconds(600);
        String written = "{\"written\":" + now.minusSeconds(5).toEpochMilli() + "}";
        List<MatchSample> backlogged = List.of(row(T.minusSeconds(30), 0, null), row(T, 0, written));
        assertEquals(T, LogWindowCount.end(backlogged, now, 30), "the end waits at where counting reached");
        assertEquals(null, LogWindowCount.end(List.of(row(T.minusSeconds(30), 0, null), row(T, 0, null)), now, 30),
                "control: a row that wasn't written lately is a node that stopped");

        // Rows written every 30 seconds while their time stood still, then the backlog clears: no gap.
        List<MatchSample> rows = new ArrayList<>();
        rows.add(row(T.minusSeconds(30), 0, null));
        for (int k = 0; k < 20; k++) {
            rows.add(row(T, 0, "{\"written\":" + T.plusSeconds(30L * k).toEpochMilli() + "}"));
        }
        rows.add(row(T.plusSeconds(600), 2, "{\"1300\":2}"));
        LogWindowCount.Windows windows = LogWindowCount.judge(rows, 60, 1_360, 1_360, Long.MIN_VALUE,
                T.plusSeconds(601), 60);
        assertTrue(windows.complete(1_360), "[1300, 1360) was watched: rows kept being written");
        assertEquals(2, windows.count(1_360));
    }

    /**
     * Over seeded random rows from one or two nodes (gaps longer than the
     * allowance, incomplete rows, rows without per-second counts, seconds
     * anywhere), every window's count and completeness from the per-second
     * sums equal a plain reading of the rules, window by window.
     */
    @Test
    void everyWindowMatchesAPlainReadingOfTheRules() {
        Random random = new Random(20_261_201L);
        int windows = 0;
        for (int n = 0; n < 400; n++) {
            List<MatchSample> rows = randomRows(random);
            long newest = Long.MAX_VALUE;
            String node = null;
            for (int i = rows.size() - 1; i >= 0; i--) {
                if (!rows.get(i).nodeId().equals(node)) {
                    node = rows.get(i).nodeId();
                    newest = Math.min(newest, rows.get(i).sampleTime().getEpochSecond());
                }
            }
            long length = 10 + random.nextInt(120);
            long lastEnd = newest - random.nextInt(30);
            long firstEnd = lastEnd - random.nextInt(400);
            long first = random.nextInt(4) == 0 ? firstEnd - random.nextInt(200) : Long.MIN_VALUE;
            Instant now = Instant.ofEpochSecond(newest + random.nextInt((int) (2 * A)));
            LogWindowCount.Windows judged = LogWindowCount.judge(rows, length, firstEnd, lastEnd, first, now, A);
            List<Long> pieceEnds = new ArrayList<>();
            judged.pieceEnds().forEachRemaining((long end) -> pieceEnds.add(end));
            int piece = 0;
            for (long end = firstEnd; end <= lastEnd; end++) {
                String context = "case " + n + ", window ending " + end + ", rows " + rows;
                assertEquals(plainCount(rows, end - length, end, first), judged.count(end), context);
                assertEquals(plainComplete(rows, end - length, end, first, now), judged.complete(end), context);
                // Every window of a piece has the count and completeness of the piece's last.
                while (pieceEnds.get(piece) < end) {
                    piece++;
                }
                assertEquals(judged.count(pieceEnds.get(piece)), judged.count(end), context);
                assertEquals(judged.complete(pieceEnds.get(piece)), judged.complete(end), context);
                windows++;
            }
            assertEquals(lastEnd, pieceEnds.get(pieceEnds.size() - 1));
        }
        assertTrue(windows > 50_000, "windows: " + windows);
    }

    /** The lines in [start, end): per-second counts by second, rows without them only when wholly inside. */
    private static long plainCount(List<MatchSample> rows, long start, long end, long first) {
        long count = 0;
        for (int i = 0; i < rows.size(); i++) {
            MatchSample row = rows.get(i);
            TreeMap<Long, Long> seconds = storedSeconds(row);
            if (seconds != null) {
                for (Map.Entry<Long, Long> second : seconds.entrySet()) {
                    if (second.getKey() >= start && second.getKey() < end && second.getKey() >= first) {
                        count += second.getValue();
                    }
                }
            } else if (holdsItsSpan(rows, i, start, end, first)) {
                count += row.matchCount();
            }
        }
        return count;
    }

    /**
     * Whether the window {@code [start, end)} holds the whole span of the
     * row without per-second counts at {@code i}: from its node's previous
     * row's second, which must be known and not before the save's second,
     * through the second of the latest of a second after its own time, its
     * {@code until} and its {@code written}.
     */
    private static boolean holdsItsSpan(List<MatchSample> rows, int i, long start, long end, long first) {
        MatchSample before = neighbour(rows, i, -1);
        if (before == null) {
            return false;
        }
        long from = before.sampleTime().getEpochSecond();
        return from >= first && from >= start && spanEnd(rows.get(i)) <= end - 1;
    }

    /** The last second a row without per-second counts can hold a line in. */
    private static long spanEnd(MatchSample row) {
        long latest = Math.max(row.sampleTime().toEpochMilli() + 1_000, writtenAt(row));
        String stored = row.secondCounts();
        if (stored != null && stored.contains("\"until\"")) {
            latest = Math.max(latest, storedField(stored, "until"));
        }
        return Math.floorDiv(latest, 1000L);
    }

    /** When a row was written: its {@code written} when it keeps one and that is later, else its time. */
    private static long writtenAt(MatchSample row) {
        long at = row.sampleTime().toEpochMilli();
        String stored = row.secondCounts();
        return stored != null && stored.contains("\"written\"") ? Math.max(at, storedField(stored, "written")) : at;
    }

    private static long storedField(String stored, String key) {
        try {
            return Json.mapper().readTree(stored).get(key).asLong();
        } catch (Exception unreadable) {
            throw new AssertionError(stored, unreadable);
        }
    }

    /**
     * Complete when every node has a row at or up to the allowance before the
     * start, no two consecutive rows written further apart than the allowance
     * across the window, a newest row at or after the end and written within
     * the allowance of now; no incomplete row could have lost a line inside (from its
     * node's previous row to its {@code until}, or for a row without one, to
     * its node's next row, never before its own time); and every row without
     * per-second counts whose span (see {@link #holdsItsSpan}) overlaps the
     * window is held whole by it, a row whose span start isn't known
     * overlapping every window from the start of the rows read up to its
     * span's end.
     */
    private static boolean plainComplete(List<MatchSample> rows, long start, long end, long first, Instant now) {
        if (rows.isEmpty()) {
            return false;
        }
        Instant s = Instant.ofEpochSecond(start);
        Instant e = Instant.ofEpochSecond(end);
        boolean anchored = false;
        for (int i = 0; i < rows.size(); i++) {
            MatchSample row = rows.get(i);
            MatchSample before = neighbour(rows, i, -1);
            MatchSample after = neighbour(rows, i, 1);
            Instant at = row.sampleTime();
            if (before == null) {
                anchored = false;
            }
            if (!at.isAfter(s) && !at.isBefore(s.minusSeconds(A))) {
                anchored = true;
            }
            if (before != null && at.isAfter(s) && before.sampleTime().isBefore(e)
                    && writtenAt(row) - writtenAt(before) > A * 1000) {
                return false; // the node wrote nothing for longer than the allowance
            }
            if (!row.complete() && !lostUntil(row, after).isBefore(s)
                    && (before == null || before.sampleTime().isBefore(e))) {
                return false;
            }
            if (storedSeconds(row) == null && row.matchCount() > 0 && spanEnd(row) >= start
                    && (before == null || before.sampleTime().isBefore(e)) && !holdsItsSpan(rows, i, start, end, first)) {
                return false; // its lines could be in the window, but not all of them
            }
            if (after == null) {
                if (!anchored || at.isBefore(e) || writtenAt(row) < now.minusSeconds(A).toEpochMilli()) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * This test's own reading of a row's per-second counts: {@code null} when
     * absent, unreadable or not adding up to its count; {@code until} and
     * {@code written} are not seconds.
     */
    private static TreeMap<Long, Long> storedSeconds(MatchSample row) {
        if (row.secondCounts() == null || row.secondCounts().isBlank()) {
            return null;
        }
        try {
            JsonNode stored = Json.mapper().readTree(row.secondCounts());
            TreeMap<Long, Long> seconds = new TreeMap<>();
            long total = 0;
            for (Iterator<Map.Entry<String, JsonNode>> fields = stored.fields(); fields.hasNext(); ) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (!field.getKey().equals("until") && !field.getKey().equals("written")) {
                    seconds.put(Long.parseLong(field.getKey()), field.getValue().asLong());
                    total += field.getValue().asLong();
                }
            }
            return total == row.matchCount() ? seconds : null;
        } catch (Exception unreadable) {
            return null;
        }
    }

    /** This test's own reading of an incomplete row's lost-line limit. */
    private static Instant lostUntil(MatchSample row, MatchSample after) {
        Instant limit = after != null ? after.sampleTime() : row.sampleTime();
        String stored = row.secondCounts();
        int key = stored == null ? -1 : stored.indexOf("\"until\":");
        if (key >= 0) {
            int from = key + "\"until\":".length();
            int to = from;
            while (to < stored.length() && Character.isDigit(stored.charAt(to))) {
                to++;
            }
            limit = Instant.ofEpochMilli(Long.parseLong(stored.substring(from, to)));
        }
        return limit.isBefore(row.sampleTime()) ? row.sampleTime() : limit;
    }

    private static MatchSample neighbour(List<MatchSample> rows, int i, int step) {
        int j = i + step;
        return j >= 0 && j < rows.size() && rows.get(j).nodeId().equals(rows.get(i).nodeId()) ? rows.get(j) : null;
    }

    private static List<MatchSample> randomRows(Random random) {
        List<MatchSample> rows = new ArrayList<>();
        int nodes = 1 + random.nextInt(2);
        for (int node = 0; node < nodes; node++) {
            long at = T.minusSeconds(300).toEpochMilli() + random.nextInt(60_000);
            long stop = T.plusSeconds(900).toEpochMilli() - random.nextInt(100_000);
            long previous = at - 30_000;
            while (at < stop) {
                int count = random.nextInt(5) == 0 ? 0 : random.nextInt(4);
                String seconds = null;
                if (count > 0 && random.nextInt(8) != 0) {
                    TreeMap<Long, Long> keys = new TreeMap<>();
                    for (int line = 0; line < count; line++) {
                        long time = random.nextInt(20) == 0 ? at - random.nextInt(300_000)
                                : previous + (long) (random.nextDouble() * (at - previous + 1_500));
                        keys.merge(Math.floorDiv(time, 1000L), 1L, Long::sum);
                    }
                    StringBuilder json = new StringBuilder("{");
                    keys.forEach((second, lines) -> json.append(json.length() > 1 ? "," : "")
                            .append('"').append(second).append("\":").append(lines));
                    seconds = json.append('}').toString();
                }
                boolean complete = random.nextInt(10) != 0;
                if (count > 0 && seconds == null) {
                    // A row without per-second counts says when its flush drained, as the flush job writes it.
                    seconds = withKey(null, "until", at + random.nextInt(3_000));
                } else if (!complete && random.nextInt(4) != 0) {
                    // Most incomplete rows say when their loss was taken: a few seconds after the row's time.
                    seconds = withKey(seconds, "until", at + random.nextInt(8_000));
                }
                if (random.nextInt(6) == 0) {
                    // A row a backlog held back says when it was written, more than the margin after its time.
                    seconds = withKey(seconds, "written", at + 1_001 + random.nextInt(20_000));
                }
                rows.add(new MatchSample(null, "node-" + node, 1, null, Instant.ofEpochMilli(at), count, null,
                        complete, seconds));
                previous = at;
                at += random.nextInt(12) == 0 ? 60_000 + random.nextInt(200_000) : 1 + random.nextInt(45_000);
            }
        }
        return rows;
    }

    /** The stored JSON with one more key. */
    private static String withKey(String json, String key, long value) {
        String field = "\"" + key + "\":" + value;
        return json == null ? "{" + field + "}" : json.replaceFirst("}$", "," + field + "}");
    }

    private static MatchSample row(Instant time, long count, String seconds) {
        return new MatchSample(null, "node-a", 1, null, time, count, null, true, seconds);
    }
}
