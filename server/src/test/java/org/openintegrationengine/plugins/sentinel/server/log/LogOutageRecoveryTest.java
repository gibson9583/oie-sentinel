/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.log;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LoggerContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import com.fasterxml.jackson.databind.JsonNode;
import com.mirth.connect.server.logging.MirthLog4jFilter;

import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;
import org.openintegrationengine.plugins.sentinel.server.db.MatchSampleRepository;
import org.openintegrationengine.plugins.sentinel.server.evaluate.EvaluationOutcome;
import org.openintegrationengine.plugins.sentinel.server.evaluate.LogEventsEvaluator;
import org.openintegrationengine.plugins.sentinel.server.service.SettingsService;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.SentinelSettings;
import org.openintegrationengine.plugins.sentinel.shared.model.TriggerState;

/**
 * The maintainer's case, through the flush job, the real Derby schema and the
 * evaluator: one matching line a second while count writes fail for more
 * seconds than a row keeps per-second counts for, then writes resume. The
 * row written then knows only its line count and the time its lines can be
 * in, so only a window holding all of that time counts them.
 */
class LogOutageRecoveryTest {

    /** Seconds of failed count writes, one matching line in each. */
    private static final int OUTAGE = LogMatchCounter.MAX_SECONDS + 100;

    private LogMatchTestDatabase database;
    private LoggerContext context;
    private LogPipeline pipeline;

    @BeforeEach
    void setup() throws Exception {
        LogEventAppender.detach();
        database = new LogMatchTestDatabase();
        database.setting("evaluator.interval.seconds", 30); // so a 30-second window is allowed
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
     * The review's case: "at least 100 in 30 seconds" opened a problem
     * reporting 3,601 lines in 30 seconds after the outage, though no 30
     * seconds held more than 30. No 30-second window holds the row's whole
     * outage, so none counts its lines: no breach, and the windows that
     * overlap the outage are incomplete. "At most 5 in 30 seconds" can't
     * breach on those windows either. "At least 100 in 2 hours" holds the
     * whole outage, so it counts every line and breaches. And the lines
     * since the previous check, over an evaluation right after the outage
     * row is written and the next one, hold every line once.
     */
    @Test
    void anOutageRowCountsOnlyInWindowsHoldingAllOfItsTime() throws Exception {
        Monitor atLeast = database.logMonitor("at least",
                "{\"condition\": \"AT_LEAST\", \"threshold\": 100, \"windowSeconds\": 30}");
        Monitor atMost = database.logMonitor("at most",
                "{\"condition\": \"AT_MOST\", \"threshold\": 5, \"windowSeconds\": 30}");
        Monitor twoHours = database.logMonitor("two hours",
                "{\"condition\": \"AT_LEAST\", \"threshold\": 100, \"windowSeconds\": 7200}");
        SentinelSettings settings = SettingsService.get();
        LogPipeline healthy = spy(pipeline);
        doReturn(null).when(healthy).notCountingReason();
        Instant x = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(3 * 3_600);
        LogMatchFlushJob.flush(healthy, "node-a", () -> x); // the first row after a start is incomplete
        LogMatchFlushJob.flush(healthy, "node-a", () -> x.plusSeconds(30));
        // What each monitor's evaluator had judged before the outage.
        List<TriggerState> priors = new ArrayList<>();
        for (Monitor monitor : List.of(atLeast, atMost, twoHours)) {
            priors.add(prior(monitor, LogEventsEvaluator.evaluate(monitor, x.plusSeconds(31), settings),
                    x.plusSeconds(31)));
        }

        try (MockedStatic<MatchSampleRepository> samples = mockStatic(MatchSampleRepository.class,
                CALLS_REAL_METHODS)) {
            samples.when(() -> MatchSampleRepository.insertSamples(any()))
                    .thenThrow(new IllegalStateException("database away"));
            for (int k = 0; k < OUTAGE; k++) {
                line(healthy, x.plusSeconds(30 + k).plusMillis(500));
                if ((k + 1) % 300 == 0) {
                    Instant at = x.plusSeconds(31 + k);
                    LogMatchFlushJob.flush(healthy, "node-a", () -> at); // its counts wait for the next flush
                }
            }
        }
        Instant resumed = x.plusSeconds(31 + OUTAGE);
        LogMatchFlushJob.flush(healthy, "node-a", () -> resumed);
        for (int k = 0; k < 90; k++) {
            line(healthy, resumed.plusSeconds(k).plusMillis(500));
            if ((k + 1) % 30 == 0) {
                Instant at = resumed.plusSeconds(k + 1);
                LogMatchFlushJob.flush(healthy, "node-a", () -> at);
            }
        }

        List<MatchSample> rows = MatchSampleRepository.listCountRows(atLeast.getId(), x.minusSeconds(60),
                resumed.plusSeconds(120));
        MatchSample outage = rows.get(2);
        assertEquals(OUTAGE, outage.matchCount(), "the outage's lines in one row");
        assertNull(Json.mapper().readTree(outage.secondCounts()).get(String.valueOf(x.getEpochSecond() + 30)),
                "kept without per-second counts: " + outage.secondCounts());

        // The review's case: an evaluation that ran right after the outage row was written, and the next one.
        // Neither window range holds the outage row's span, and before this its lines showed in neither
        // evaluation's count of lines since the previous check.
        EvaluationOutcome justAfter = LogEventsEvaluator.evaluate(atLeast, resumed.plusSeconds(1), settings,
                priors.get(0));
        EvaluationOutcome minuteAfter = LogEventsEvaluator.evaluate(atLeast, resumed.plusSeconds(61), settings,
                prior(atLeast, justAfter, resumed.plusSeconds(1)));
        JsonNode first = Json.mapper().readTree(justAfter.getValueJson());
        JsonNode second = Json.mapper().readTree(minuteAfter.getValueJson());
        // The second covers through resumed + 59: the lines after the outage in the seconds resumed to + 58.
        assertEquals(OUTAGE + 59, first.path("spanCount").asLong() + second.path("spanCount").asLong(),
                "every line once: " + first + " then " + second);
        assertEquals(OUTAGE, first.path("spanCountWithoutSeconds").asLong()
                + second.path("spanCountWithoutSeconds").asLong(), "the outage row's lines, their times unknown");

        Instant now = resumed.plusSeconds(91);
        EvaluationOutcome atLeastOutcome = LogEventsEvaluator.evaluate(atLeast, now, settings, priors.get(0));
        EvaluationOutcome atMostOutcome = LogEventsEvaluator.evaluate(atMost, now, settings, priors.get(1));
        EvaluationOutcome twoHoursOutcome = LogEventsEvaluator.evaluate(twoHours, now, settings, priors.get(2));

        JsonNode atLeastValue = Json.mapper().readTree(atLeastOutcome.getValueJson());
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, atLeastOutcome.getResult(),
                atLeastOutcome.getValueJson());
        assertEquals(30, atLeastValue.path("count").asLong(), "the busiest 30 seconds after the outage");
        assertEquals(resumed.getEpochSecond() + 89 - (x.getEpochSecond() + 29), atLeastValue.path("windows").asLong(),
                "every window end since the last judged one, once");

        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA, atMostOutcome.getResult(),
                atMostOutcome.getValueJson());
        assertEquals(0, Json.mapper().readTree(atMostOutcome.getValueJson()).path("count").asLong(),
                "the fewest: a window overlapping the outage, incomplete, so not a breach");

        JsonNode twoHoursValue = Json.mapper().readTree(twoHoursOutcome.getValueJson());
        assertEquals(EvaluationOutcome.Result.BREACH, twoHoursOutcome.getResult(), twoHoursOutcome.getValueJson());
        assertEquals(OUTAGE + 89, twoHoursValue.path("count").asLong(),
                "the outage's lines and those after it, to the newest second counted");
        assertEquals(Instant.ofEpochSecond(resumed.getEpochSecond() + 89).toString(),
                twoHoursValue.path("windowEnd").asText());
    }

    /** The trigger state an evaluation at {@code at} leaves, as the evaluator job stores it. */
    private static TriggerState prior(Monitor monitor, EvaluationOutcome outcome, Instant at) {
        TriggerState prior = new TriggerState();
        prior.setMonitorId(monitor.getId());
        prior.setLastValueJson(outcome.getValueJson());
        prior.setLastEvaluatedTime(at);
        return prior;
    }

    private static void line(LogPipeline pipeline, Instant time) {
        pipeline.counter().record(new LogQueue.Line(time.toEpochMilli(), Level.ERROR, "x", "boom", null));
    }
}
