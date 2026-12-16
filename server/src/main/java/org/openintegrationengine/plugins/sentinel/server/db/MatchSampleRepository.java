/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.db;

import java.io.StringReader;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.mirth.connect.server.util.SqlConfig;

/**
 * Persistence for {@code sentinel_match_sample}, the counts table of Log
 * monitors.
 *
 * <p>Each row is a node's heartbeat for a monitor: written every flush, zero
 * counts included, so the evaluator can tell "no matches" from "no data". Its
 * {@code channel_id} is always {@code NULL}; the reads ask for such rows. Each
 * node writes only its own rows, so the insert takes no leadership fence; the
 * prune is leader-only and fenced, like the activity-sample prune.</p>
 */
public final class MatchSampleRepository {

    private static final String NAMESPACE = "Sentinel";
    private static final String DEFINITION_PREFIX = "{\"" + MatchSample.DEFINITION + "\":\"";
    private static final Logger log = LoggerFactory.getLogger(MatchSampleRepository.class);
    // Reading the field after metadata can touch a numeric second key.
    private static final JsonFactory METADATA = JsonFactory.builder()
            .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES).build();

    private MatchSampleRepository() {
    }

    private static String stmt(String id) {
        return NAMESPACE + "." + id;
    }

    /**
     * Writes one flush in a single JDBC batch, all or nothing. A confirmed
     * deadlock victim is rolled back and retried once.
     *
     * @param samples ids are ignored; {@code null} or empty opens no session
     * @throws RepositoryException on persistence failure, not logged here: the
     *         flush job logs it once, with what it keeps
     */
    public static void insertSamples(List<MatchSample> samples) {
        if (samples == null || samples.isEmpty()) {
            return;
        }
        try {
            List<Map<String, Object>> rows = new ArrayList<>(samples.size());
            for (MatchSample sample : samples) rows.add(toColumnMap(sample));
            BatchInsert.run(stmt("insertMatchSample"), rows, LeaseFence.unmanaged(), "match sample batch");
        } catch (Exception e) {
            throw new RepositoryException(e);
        }
    }

    /**
     * A monitor's heartbeat rows (no channel) in an inclusive range, without
     * their matched lines: what the evaluator needs to count a window to the
     * second and to see which nodes covered it.
     *
     * <p>Each evaluation reads every row in the window again. At the default
     * 30-second collector interval that is 2,880 rows per node for a 24-hour
     * window and about 20,000 for the longest window the default 7-day
     * retention allows. Kept simple on purpose; if that read shows up, keep a
     * running total per node instead.</p>
     *
     * @param to the inclusive upper index time, or {@code null} to read all rows after the lower bound
     * @return rows ordered by node id, then coverage time, with
     *         {@code samplesJson} left {@code null}; never {@code null}
     * @throws RepositoryException on persistence failure
     */
    public static List<MatchSample> listCountRows(int monitorId, Instant from, Instant to) {
        return countRows(monitorId, from, to, null, 0);
    }

    /** Positive rows from a writer that were still unseen at its last read. */
    public static List<MatchSample> listNewPositiveRows(int monitorId, Instant from, Instant to,
            String nodeId, long after) {
        return from.isAfter(to) ? List.of() : countRows(monitorId, from, to, nodeId, after);
    }

    private static List<MatchSample> countRows(int monitorId, Instant from, Instant to, String nodeId, long after) {
        try {
            Map<String, Object> params = range(monitorId, from, to);
            params.put("nodeId", nodeId);
            params.put("after", after);
            List<Map<String, Object>> rows = SqlConfig.getInstance().getSqlSessionManager()
                    .selectList(stmt("listMatchSampleCounts"), params);
            List<MatchSample> samples = new ArrayList<>(rows.size());
            boolean reindexed = false;
            for (Map<String, Object> row : rows) {
                Object sampleTime = row.get("sample_time");
                String counts = (String) row.get("second_counts");
                CountMetadata metadata = countMetadata(counts);
                reindexed |= metadata.coveredThrough() != null;
                samples.add(new MatchSample(((Number) row.get("id")).longValue(), (String) row.get("node_id"), monitorId, null,
                        sampleTime != null ? ((Timestamp) sampleTime).toInstant() : null,
                        toLong(row.get("match_count")), null, toBoolean(row.get("complete")),
                        counts, metadata.coveredThrough(), metadata.definition()));
            }
            if (reindexed) {
                samples.sort(Comparator.comparing(MatchSample::nodeId).thenComparing(MatchSample::coverageTime)
                        .thenComparing(MatchSample::id));
            }
            return samples;
        } catch (Exception e) {
            log.error("Failed to list match counts for monitor {} from {} to {}", monitorId, from, to, e);
            throw new RepositoryException(e);
        }
    }

    private record CountMetadata(String definition, Instant coveredThrough) {
        private static final CountMetadata LEGACY = new CountMetadata(null, null);
    }

    private static CountMetadata countMetadata(String counts) {
        if (counts == null || !counts.startsWith(DEFINITION_PREFIX)) {
            return CountMetadata.LEGACY;
        }
        // The writer puts metadata before the per-second keys. Read only those
        // fields here; the window judge parses the counts when it needs them.
        try (JsonParser parser = METADATA.createParser(new StringReader(counts))) {
            parser.nextToken();
            parser.nextFieldName();
            String definition = parser.nextTextValue();
            Instant coveredThrough = MatchSample.COVERED_THROUGH.equals(parser.nextFieldName())
                    ? Instant.parse(parser.nextTextValue()) : null;
            return new CountMetadata(definition, coveredThrough);
        } catch (Exception unreadable) {
            return CountMetadata.LEGACY;
        }
    }

    /**
     * One node's newest rows that keep samples, inclusive range.
     *
     * @param limit the most rows to return
     * @return rows with a non-null {@code samplesJson}, newest first; never
     *         {@code null}
     * @throws RepositoryException on persistence failure
     */
    public static List<MatchSample> listRecentSamples(int monitorId, String nodeId, Instant from, Instant to,
            int limit) {
        try {
            Map<String, Object> params = range(monitorId, from, to);
            params.put("nodeId", nodeId);
            params.put("limit", limit);
            List<Map<String, Object>> rows = SqlConfig.getInstance().getSqlSessionManager()
                    .selectList(stmt("listRecentMatchSamples"), params);
            List<MatchSample> samples = new ArrayList<>(rows.size());
            for (Map<String, Object> row : rows) samples.add(toSample(row));
            return samples;
        } catch (Exception e) {
            log.error("Failed to list recent match samples for monitor {} on node {}", monitorId, nodeId, e);
            throw new RepositoryException(e);
        }
    }

    /** Reads matched lines from a small batch of count rows already seen by the evaluator. */
    public static List<MatchSample> listSamplesById(int monitorId, List<Long> ids) {
        try {
            List<Map<String, Object>> rows = SqlConfig.getInstance().getSqlSessionManager()
                    .selectList(stmt("listMatchSamplesById"), Map.of("monitorId", monitorId, "ids", ids));
            return rows.stream().map(MatchSampleRepository::toSample).toList();
        } catch (Exception e) {
            log.error("Failed to list matched lines for monitor {}", monitorId, e);
            throw new RepositoryException(e);
        }
    }

    /**
     * Deletes rows older than the cutoff in bounded passes, for the leader's
     * retention job; see {@link ChunkedDelete}.
     *
     * @return the number of rows deleted across all passes
     * @throws RepositoryException on persistence failure
     */
    public static int deleteSamplesOlderThan(Instant cutoff, LeaseFence fence) {
        return ChunkedDelete.run(stmt("deleteMatchSamplesOlderThan"), cutoff, "match samples", fence);
    }

    private static Map<String, Object> range(int monitorId, Instant from, Instant to) {
        Map<String, Object> params = new HashMap<>();
        params.put("monitorId", monitorId);
        params.put("from", toTimestamp(from));
        params.put("to", toTimestamp(to));
        return params;
    }

    private static Map<String, Object> toColumnMap(MatchSample sample) {
        Map<String, Object> params = new HashMap<>();
        params.put("node_id", sample.nodeId());
        params.put("monitor_id", sample.monitorId());
        params.put("channel_id", sample.channelId());
        params.put("sample_time", toTimestamp(sample.sampleTime()));
        params.put("match_count", sample.matchCount());
        params.put("samples_json", sample.samplesJson());
        params.put("complete", sample.complete());
        params.put("second_counts", sample.secondCounts());
        return params;
    }

    /** A row read for its matched lines; the per-second counts are not selected, so they are {@code null}. */
    private static MatchSample toSample(Map<String, Object> row) {
        // Derby and Oracle return identity and NUMBER columns as BigDecimal.
        Object id = row.get("id");
        Object sampleTime = row.get("sample_time");
        return new MatchSample(id != null ? ((Number) id).longValue() : null, (String) row.get("node_id"),
                ((Number) row.get("monitor_id")).intValue(), (String) row.get("channel_id"),
                sampleTime != null ? ((Timestamp) sampleTime).toInstant() : null, toLong(row.get("match_count")),
                (String) row.get("samples_json"), toBoolean(row.get("complete")), null);
    }

    /** Oracle's NUMBER(1) and SQL Server's BIT come back as numbers, the others as Boolean. */
    private static boolean toBoolean(Object value) {
        return value instanceof Boolean flag ? flag : value instanceof Number number && number.intValue() != 0;
    }

    /** SUM and NUMBER(19) come back as BigDecimal on some vendors. */
    private static long toLong(Object value) {
        return value != null ? ((Number) value).longValue() : 0L;
    }

    private static Timestamp toTimestamp(Instant value) {
        return value != null ? Timestamp.from(value) : null;
    }
}
