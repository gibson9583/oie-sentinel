/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.log;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.function.Supplier;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LoggerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.mirth.connect.server.logging.MirthLog4jFilter;

import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;
import org.openintegrationengine.plugins.sentinel.server.db.MatchSampleRepository;
import org.openintegrationengine.plugins.sentinel.server.evaluate.LogWindowJudge;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;

/**
 * A flush takes its time first and drains last, reading the monitors and the
 * settings in between, and a line matched in between is in its rows. For a
 * row without per-second counts, the windows up to the drain are incomplete.
 */
class LogFlushDrainTest {

    private LogMatchTestDatabase database;
    private LoggerContext context;
    private LogPipeline pipeline;

    @BeforeEach
    void setup() throws Exception {
        LogEventAppender.detach();
        database = new LogMatchTestDatabase();
        context = LogEventAppenderTest.engineLikeContext();
        pipeline = new LogPipeline(new MirthLog4jFilter(), System::nanoTime);
        pipeline.runFinalFlushWith(Runnable::run);
    }

    @AfterEach
    void cleanup() throws Exception {
        pipeline.stop();
        context.stop();
        database.close();
    }

    /**
     * The review's case: the flush at X.950 takes its time, a line logged at
     * X+1.1 is matched while it reads the monitors, and it drains at X+1.5.
     * The row, without per-second counts after more seconds than it keeps,
     * counted its lines at its own second, X-1, and the window starting at
     * X+1, which holds that line by its own time, was judged complete. Its
     * lines now count only in a window holding its whole span, which no
     * 10-second window does.
     */
    @Test
    void aRowWithoutPerSecondCountsHoldsTheWindowsUpToItsDrainIncomplete() throws Exception {
        Monitor monitor = database.logMonitor("errors", "{}");
        LogPipeline healthy = spy(pipeline);
        doReturn(null).when(healthy).notCountingReason();
        Instant x = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(600);
        Instant start = x.minusSeconds(LogMatchCounter.MAX_SECONDS + 400);
        LogMatchFlushJob.flush(healthy, "node-a", () -> start); // the first row after a start is incomplete
        // Lines in more seconds than a row keeps per-second counts for, as after an hour of failed writes.
        for (int second = 1; second <= LogMatchCounter.MAX_SECONDS + 1; second++) {
            line(healthy, start.plusSeconds(second));
        }
        int[] calls = {0};
        Supplier<Instant> clock = () -> {
            calls[0]++;
            if (calls[0] == 1) {
                return x.plusMillis(950); // the flush's time, taken first
            }
            if (calls[0] == 2) {
                line(healthy, x.plusMillis(1_100)); // matched while the flush reads the monitors
            }
            return x.plusMillis(1_500);
        };
        LogMatchFlushJob.flush(healthy, "node-a", clock);
        line(healthy, x.plusSeconds(20));
        LogMatchFlushJob.flush(healthy, "node-a", () -> x.plusSeconds(30)); // a row with per-second counts

        List<MatchSample> rows = MatchSampleRepository.listCountRows(monitor.getId(), start.minusSeconds(60),
                x.plusSeconds(60));
        assertEquals(List.of(0L, (long) LogMatchCounter.MAX_SECONDS + 2, 1L),
                rows.stream().map(MatchSample::matchCount).toList());
        assertEquals(List.of(false, true, true), rows.stream().map(MatchSample::complete).toList());
        assertEquals(x.minusMillis(50), rows.get(1).sampleTime(), "a second before the flush's time");
        assertTrue(calls[0] >= 3, "the clock was read after the drain: " + calls[0]);
        String stored = rows.get(1).secondCounts();
        assertTrue(stored == null || Json.mapper().readTree(stored).get(String.valueOf(start.getEpochSecond() + 1))
                == null, "no per-second counts: " + stored);

        long length = 10;
        Instant now = x.plusSeconds(31);
        long holdingTheLine = x.getEpochSecond() + 1 + length;
        assertEquals(0, LogWindowJudge.count(rows, length, holdingTheLine, now, 60), "no credit from the row");
        assertFalse(LogWindowJudge.complete(rows, length, holdingTheLine, now, 60),
                "[X+1, X+11) holds the line matched at X+1.1");
        assertTrue(LogWindowJudge.complete(rows, length, holdingTheLine + 1, now, 60),
                "control: [X+2, X+12) starts after the drain");
    }

    private static void line(LogPipeline pipeline, Instant time) {
        pipeline.counter().record(new LogQueue.Line(time.toEpochMilli(), Level.ERROR, "x", "boom", null));
    }
}
