/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.db;

import java.time.Instant;

/**
 * One row of {@code sentinel_match_sample}: what one node counted for a Log
 * monitor since its previous flush. Server-side only.
 *
 * @param id          database id; {@code null} until read back
 * @param nodeId      the node that counted
 * @param monitorId   the monitor the count belongs to
 * @param channelId   always {@code null}: a Log monitor's counts belong to no
 *                    channel
 * @param sampleTime  indexed time for finding this row, generally its coverage time
 * @param matchCount  matches since the node's previous flush, not a running
 *                    total
 * @param samplesJson the kept matches as a JSON array, or {@code null} when
 *                    the monitor keeps none
 * @param complete    whether every line in the interval was checked; false
 *                    after dropped lines, a detached appender, a timed-out
 *                    pattern check or a restart
 * @param secondCounts the matches per second of the lines' own time, as a
 *                    JSON object of epoch second to count, for example
 *                    {@code {"1764072000":3}}; only seconds with matches.
 *                    rows without per-second counts can still carry metadata
 * @param coveredThrough original coverage time for an indexed delayed row, otherwise {@code null}
 * @param definitionKey persisted monitor definition that produced this row, or {@code null} for older rows
 */
public record MatchSample(Long id, String nodeId, int monitorId, String channelId, Instant sampleTime,
        long matchCount, String samplesJson, boolean complete, String secondCounts, Instant coveredThrough,
        String definitionKey) {

    public static final String DEFINITION = "definition";

    /** Metadata key in secondCounts for the exact original coverage time. */
    public static final String COVERED_THROUGH = "coveredThrough";

    public MatchSample(Long id, String nodeId, int monitorId, String channelId, Instant sampleTime,
            long matchCount, String samplesJson, boolean complete, String secondCounts) {
        this(id, nodeId, monitorId, channelId, sampleTime, matchCount, samplesJson, complete, secondCounts, null, null);
    }

    /** When counting had reached, even if the database locates the row by a newer match. */
    public Instant coverageTime() {
        return coveredThrough != null ? coveredThrough : sampleTime;
    }

    /** A row without per-second counts. */
    public MatchSample(Long id, String nodeId, int monitorId, String channelId, Instant sampleTime,
            long matchCount, String samplesJson, boolean complete) {
        this(id, nodeId, monitorId, channelId, sampleTime, matchCount, samplesJson, complete, null);
    }
}
