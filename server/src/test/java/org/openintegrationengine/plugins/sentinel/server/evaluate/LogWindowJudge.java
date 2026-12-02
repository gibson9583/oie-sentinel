/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.evaluate;

import java.time.Instant;
import java.util.List;

import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;

/** How the evaluator judges one window from count rows, for tests in other packages. */
public final class LogWindowJudge {

    private LogWindowJudge() {
    }

    /**
     * Whether the window of {@code length} seconds ending at {@code end}
     * (epoch seconds) is complete, judged at {@code now} with this coverage
     * allowance in seconds.
     */
    public static boolean complete(List<MatchSample> rows, long length, long end, Instant now, long allowance) {
        return LogWindowCount.judge(rows, length, end, end, Long.MIN_VALUE, now, allowance).complete(end);
    }

    /** The lines counted in that window. */
    public static long count(List<MatchSample> rows, long length, long end, Instant now, long allowance) {
        return LogWindowCount.judge(rows, length, end, end, Long.MIN_VALUE, now, allowance).count(end);
    }
}
