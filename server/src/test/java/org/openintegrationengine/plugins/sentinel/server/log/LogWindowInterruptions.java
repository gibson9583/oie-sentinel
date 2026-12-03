/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.log;

import org.apache.logging.log4j.core.Filter;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.filter.AbstractFilter;

/**
 * What interrupts a {@link LogWindowScenario}: settings changes, saves, a
 * disable and enable, an evaluator pause, the appender going missing, and an
 * engine crash and restart.
 */
final class LogWindowInterruptions {

    private LogWindowInterruptions() {
    }

    static void change(LogWindowScenario s) {
        s.settings.setCollectorIntervalSeconds(s.pick(LogWindowScenario.COLLECTORS));
        s.settings.setEvaluatorIntervalSeconds(s.pick(LogWindowScenario.EVALUATORS));
        s.pendingFlushInterval = s.settings.getCollectorIntervalSeconds();
        s.features.add("interval change");
    }

    /** One of the case's monitors is saved; the others carry on counting. */
    static void save(LogWindowScenario s) {
        pick(s).save(s.now);
        s.features.add(s.watches.size() > 1 ? "one monitor saved while another counted on" : "save");
        s.features.add("save");
    }

    static void disable(LogWindowScenario s) {
        s.watches.get(0).monitor.setEnabled(false);
        s.features.add("disable");
    }

    static void enable(LogWindowScenario s) {
        s.watches.get(0).monitor.setEnabled(true);
        s.watches.get(0).save(s.now); // enabling starts the count afresh, as a save does
        s.features.add("save");
    }

    private static LogWindowWatch pick(LogWindowScenario s) {
        return s.watches.get(s.random.nextInt(s.watches.size()));
    }

    /** The evaluator stops for a while (a long pause, a lost lease), while the flushes go on. */
    static void pause(LogWindowScenario s) {
        s.pausedUntil = s.now + 2 * s.windowMillis() + s.random.nextInt((int) (3 * s.windowMillis()));
        s.features.add("evaluator pause");
    }

    /** A reconfiguration of the engine's logging leaves the appender out, until the next flush checks. */
    static void goAway(LogWindowScenario s) {
        s.away = true;
    }

    /** The engine stops without a last flush: what was queued or counted and not written is gone. */
    static void crash(LogWindowScenario s) {
        s.queued.forEach(line -> s.lostToAll(line, "crash"));
        s.queued.clear();
        for (LogWindowWatch watch : s.watches) {
            watch.countedSinceFlush.forEach(line -> watch.ledger.lost(line, "crash"));
            watch.countedSinceFlush.clear();
            for (int r = 0; r < watch.ledger.rows.size(); r++) {
                LogWindowLedger.Row row = watch.ledger.rows.get(r);
                if (row.visibleAt() > s.now) { // its insert never committed
                    row.lines().forEach(line -> watch.ledger.lost(line, "crash"));
                    watch.ledger.rows.set(r,
                            new LogWindowLedger.Row(row.sample(), Long.MAX_VALUE, row.lines(), row.legacy(),
                                    row.writtenAt()));
                }
            }
        }
        s.epoch++;
        s.downUntil = s.now + 5_000 + s.random.nextInt((int) (2 * s.windowMillis()));
        s.schedule(s.downUntil, LogWindowScenario.Kind.START);
        s.features.add("restart");
    }

    /**
     * The engine is back: a new pipeline and the trigger state as stored. Its
     * first flush comes a while later, as the scheduler starts it; lines
     * logged before it are not counted, since no monitor is loaded yet.
     */
    static void restart(LogWindowScenario s) {
        s.reset();
        s.busyUntil = s.now;
        s.away = false;
        s.restarted = true;
        s.schedule(s.now + s.random.nextInt(s.flushInterval * 1000), LogWindowScenario.Kind.FLUSH);
        s.schedule(s.now + 1 + s.random.nextInt(s.settings.getEvaluatorIntervalSeconds() * 1000),
                LogWindowScenario.Kind.EVALUATE);
        s.watches.forEach(LogWindowWatch::restart);
    }

    /** The engine's mirth.log filter stand-in: runs the flush while a line is being checked, or throws. */
    static final class CheckHook extends AbstractFilter {
        LogWindowScenario current;

        @Override
        public Filter.Result filter(LogEvent event) {
            if (current.flushWhileChecking) {
                current.flushWhileChecking = false;
                current.runFlush();
            }
            if (LogWindowScenario.FAILING.equals(event.getMessage().getFormattedMessage())) {
                throw new IllegalStateException("simulated internal error");
            }
            return Filter.Result.NEUTRAL;
        }
    }
}
