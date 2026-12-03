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
 * lines through each.
 */
final class LogWindowNodeCounts {
    private final String nodeId;
    private long[] seconds;
    private long[] lines;
    private int size;
    private boolean ascending = true;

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

    /** The lines in the seconds from {@code from} up to {@code to}, once finished. */
    long linesBetween(long from, long to) {
        return from >= to ? 0 : linesBefore(to) - linesBefore(from);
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
