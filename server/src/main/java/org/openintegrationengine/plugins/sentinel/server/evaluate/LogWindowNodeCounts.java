/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.evaluate;

import java.util.Arrays;

/**
 * One node's lines by second in two primitive arrays sized up front, so
 * building them copies nothing. While built, they hold every pair its
 * rows add; once finished, its seconds ascending, each once, and the
 * lines through each. Apart from those, the node's rows without per-second
 * counts: for each, the first and last second its lines can be in, its
 * lines, which count only in a range holding both, and its time.
 */
final class LogWindowNodeCounts {
    private final String nodeId;
    private long[] seconds;
    private long[] lines;
    private int size;
    private boolean ascending = true;
    /** Rows without per-second counts, four values each: first second, last second, lines, the row's time. */
    private long[] spans = new long[0];

    LogWindowNodeCounts(String nodeId, int capacity) {
        this.nodeId = nodeId;
        this.seconds = new long[capacity];
        this.lines = new long[capacity];
    }

    void add(long second, long count) {
        if (size == seconds.length) { // not when the estimate holds
            seconds = Arrays.copyOf(seconds, Math.max(1, 2 * size));
            lines = Arrays.copyOf(lines, seconds.length);
        }
        ascending &= size == 0 || seconds[size - 1] <= second;
        seconds[size] = second;
        lines[size] = count;
        size++;
    }

    /**
     * A row without per-second counts, at {@code atMillis}, whose lines are
     * all in the seconds from {@code from} through {@code to}. A {@code from}
     * of {@code Long.MIN_VALUE} is a span whose start isn't known: no range
     * holds it.
     */
    void addSpan(long from, long to, long count, long atMillis) {
        spans = Arrays.copyOf(spans, spans.length + 4);
        spans[spans.length - 4] = from;
        spans[spans.length - 3] = to;
        spans[spans.length - 2] = count;
        spans[spans.length - 1] = atMillis;
    }

    /** How many rows without per-second counts were added. */
    int spans() {
        return spans.length / 4;
    }

    /** The first second the {@code k}th such row's lines can be in. */
    long spanFrom(int k) {
        return spans[4 * k];
    }

    /** The last second the {@code k}th such row's lines can be in. */
    long spanTo(int k) {
        return spans[4 * k + 1];
    }

    /**
     * Whether the seconds from {@code from} up to {@code to} count the lines
     * of this node's row at {@code atMillis} with {@code count} lines: always
     * for a row with per-second counts, and for one without them only when the
     * range holds its whole span.
     */
    boolean countsRow(long atMillis, long count, long from, long to) {
        for (int k = 0; k < spans.length; k += 4) {
            if (spans[k + 3] == atMillis && spans[k + 2] == count) {
                return spans[k] >= from && spans[k + 1] < to;
            }
        }
        return true;
    }

    /**
     * The lines in the seconds from {@code from} up to {@code to} by their own
     * second, and all the lines of every row without per-second counts whose
     * own second is in them, though their own seconds aren't known. Ranges
     * that don't overlap count each such row at most once.
     */
    long linesNewlyCovered(long from, long to) {
        long counted = from >= to ? 0 : linesBefore(to) - linesBefore(from);
        return counted + linesOfRowsAt(from, to);
    }

    /** The lines of the rows without per-second counts whose own second is from {@code from} up to {@code to}. */
    long linesOfRowsAt(long from, long to) {
        long counted = 0;
        for (int k = 0; k < spans.length; k += 4) {
            long second = Math.floorDiv(spans[k + 3], 1000L);
            if (second >= from && second < to) {
                counted += spans[k + 2];
            }
        }
        return counted;
    }

    /** Drops the pairs added since {@code mark}: a row whose per-second counts don't add up. */
    void truncate(int mark) {
        size = mark;
    }

    /** Sorts by second, adds up each second's lines, and turns them into lines through each second. */
    void finish() {
        if (!ascending) {
            sortBySecond();
        }
        int distinct = 0;
        for (int i = 0; i < size; i++) {
            if (distinct > 0 && seconds[distinct - 1] == seconds[i]) {
                lines[distinct - 1] += lines[i];
            } else {
                seconds[distinct] = seconds[i];
                lines[distinct] = lines[i];
                distinct++;
            }
        }
        size = distinct;
        for (int i = 1; i < size; i++) {
            lines[i] += lines[i - 1];
        }
    }

    String nodeId() {
        return nodeId;
    }

    /** The pairs held: while built, every one added; once finished, one per second. */
    int size() {
        return size;
    }

    /** The {@code k}th pair's second. */
    long second(int k) {
        return seconds[k];
    }

    /**
     * The lines in the seconds from {@code from} up to {@code to}, once
     * finished: by their own second, and every row without per-second counts
     * whose first and last second are both in the range.
     */
    long linesBetween(long from, long to) {
        long counted = from >= to ? 0 : linesBefore(to) - linesBefore(from);
        for (int k = 0; k < spans.length; k += 4) {
            if (spans[k] >= from && spans[k + 1] < to) {
                counted += spans[k + 2];
            }
        }
        return counted;
    }

    private long linesBefore(long second) {
        int i = LogWindowCount.firstAtOrAfter(seconds, size, second);
        return i == 0 ? 0 : lines[i - 1];
    }

    /** Heapsort of both arrays by second, in place. */
    private void sortBySecond() {
        for (int i = size / 2 - 1; i >= 0; i--) {
            siftDown(i, size);
        }
        for (int end = size - 1; end > 0; end--) {
            swap(0, end);
            siftDown(0, end);
        }
    }

    private void siftDown(int i, int n) {
        while (true) {
            int child = 2 * i + 1;
            if (child >= n) {
                return;
            }
            if (child + 1 < n && seconds[child + 1] > seconds[child]) {
                child++;
            }
            if (seconds[i] >= seconds[child]) {
                return;
            }
            swap(i, child);
            i = child;
        }
    }

    private void swap(int i, int j) {
        long second = seconds[i];
        seconds[i] = seconds[j];
        seconds[j] = second;
        long count = lines[i];
        lines[i] = lines[j];
        lines[j] = count;
    }
}
