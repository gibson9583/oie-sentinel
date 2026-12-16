/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.evaluate;

import java.util.Iterator;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;
import org.openintegrationengine.plugins.sentinel.server.log.LogMatchFlushJob;

/**
 * What a count row's stored JSON says, read once: whether it holds per-second
 * counts that add up to its count (those in range go straight into its
 * node's counts), its {@code until} and its {@code written}. The keys
 * {@code until} and {@code written} are not seconds.
 */
record LogCountRow(boolean hasSeconds, Long until, Long written, long firstSecond, long lastSecond) {

    private static final LogCountRow NONE = new LogCountRow(false, null, null, Long.MAX_VALUE, Long.MIN_VALUE);

    /**
     * Reads count rows' JSON without Jackson's shared table of field names.
     * Every per-second key is a new name, and with that table each row's
     * parse copied it: about 2,400 bytes a key, against about 130 without it
     * (measured on rows of 30 keys, Jackson 2.14.3). The names themselves
     * are read the same either way.
     */
    private static final ObjectMapper COUNT_ROWS = new ObjectMapper(
            JsonFactory.builder().disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES).build());

    /**
     * The most (second, lines) pairs the node whose rows start at {@code i}
     * can add: per row, one per field of its stored JSON (each field has a
     * colon). A row without per-second counts adds none. Read from the text
     * without parsing it.
     */
    static int pairsAtMost(List<MatchSample> rows, int i) {
        String nodeId = rows.get(i).nodeId();
        long pairs = 0;
        for (int j = i; j < rows.size() && rows.get(j).nodeId().equals(nodeId); j++) {
            MatchSample row = rows.get(j);
            if (row.matchCount() == 0) {
                continue;
            }
            String json = row.secondCounts();
            for (int c = 0; json != null && c < json.length(); c++) {
                if (json.charAt(c) == ':') {
                    pairs++;
                }
            }
        }
        return (int) Math.min(pairs, Integer.MAX_VALUE - 8);
    }

    /** @param node where the per-second counts from {@code from} up to {@code to} go, or {@code null} */
    static LogCountRow read(MatchSample row, LogWindowNodeCounts node, long from, long to) {
        String counts = row.secondCounts();
        if (counts == null || counts.isBlank()
                || row.matchCount() == 0 && !counts.contains(LogMatchFlushJob.UNTIL)
                && !counts.contains(LogMatchFlushJob.WRITTEN)) {
            return NONE;
        }
        JsonNode stored;
        try {
            stored = COUNT_ROWS.readTree(counts);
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
        long firstSecond = Long.MAX_VALUE;
        long lastSecond = Long.MIN_VALUE;
        for (Iterator<Map.Entry<String, JsonNode>> fields = stored.fields(); fields.hasNext(); ) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (LogMatchFlushJob.UNTIL.equals(field.getKey()) || LogMatchFlushJob.WRITTEN.equals(field.getKey())
                    || MatchSample.COVERED_THROUGH.equals(field.getKey()) || MatchSample.DEFINITION.equals(field.getKey())) {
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
            if (second >= from && second < to) {
                if (matches > 0) {
                    firstSecond = Math.min(firstSecond, second);
                    lastSecond = Math.max(lastSecond, second);
                }
                if (node != null) {
                    node.add(second, matches);
                }
            }
        }
        seconds &= total == row.matchCount();
        if (!seconds && node != null) {
            node.truncate(mark);
        }
        return new LogCountRow(seconds, until, written, seconds ? firstSecond : Long.MAX_VALUE,
                seconds ? lastSecond : Long.MIN_VALUE);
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
        long at = row.coverageTime().toEpochMilli();
        return written != null ? Math.max(written, at) : at;
    }

    /**
     * The latest moment, in epoch milliseconds, a line an incomplete row
     * is missing could have been logged: its {@code until}, or, for a row
     * written before that was kept, the node's next row's time (its own
     * when newest).
     */
    long lostUntil(MatchSample row, MatchSample after) {
        return until != null ? until : (after != null ? after : row).coverageTime().toEpochMilli();
    }
}
