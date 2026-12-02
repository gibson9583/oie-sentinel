/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.engine;

import java.time.Instant;
import java.util.Date;
import java.util.Properties;
import java.util.function.IntSupplier;

import org.quartz.CronScheduleBuilder;
import org.quartz.Job;
import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.SimpleScheduleBuilder;
import org.quartz.SimpleTrigger;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.quartz.TriggerKey;
import org.quartz.impl.StdSchedulerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.openintegrationengine.plugins.sentinel.server.log.LogMatchFlushJob;
import org.openintegrationengine.plugins.sentinel.shared.model.SentinelSettings;

/**
 * Owns Sentinel's private Quartz scheduler and the five background jobs:
 * the activity collector and trigger evaluator (interval-driven,
 * operator-configurable), the log match flush (on the collector's interval),
 * the hourly activity rollup, and the daily retention prune.
 *
 * <p>Why a private scheduler instead of piggybacking on an engine one: the
 * engine has no shared scheduler to join — its own precedent
 * ({@code PollConnectorJobHandler}, the Data Pruner) is one privately-built
 * {@code StdSchedulerFactory} per owner, each with a unique
 * {@code instanceName} so they coexist in Quartz's scheduler repository.
 * Sentinel follows suit with instance name "SentinelScheduler", the default
 * in-memory RAMJobStore (job state is rebuilt from settings at every plugin
 * start, so persistence would only preserve stale schedules), and a small
 * fixed thread pool of 5 — one per job, because the worst case is real: a
 * long retention prune (chunked delete after an operator lowers retention)
 * still running at :05 while the collector and a slow evaluator tick are
 * both busy would otherwise leave no thread for the rollup trigger, and a
 * missed rollup fire is the exact gap the backfill exists to cover. The log
 * match flush gets its own thread for the same reason: a flush held back for
 * two intervals makes every log monitor read as unwatched. One thread per job
 * means no Sentinel job can starve another, without ever competing with
 * message processing for more.</p>
 *
 * <p>Multi-node engines: every node builds this same scheduler and fires its
 * own ticks. Exclusivity is enforced one level down, by the
 * {@link SentinelLeadership} check each job body opens with, so a non-leader
 * node ticks and returns immediately. That is deliberate — the alternative,
 * a clustered Quartz {@code JDBCJobStore}, would couple Sentinel's scheduling
 * to the engine's database configuration (Quartz's own DDL, per-vendor
 * delegate classes, cluster clock requirements) to buy an exclusivity that a
 * single lease row already provides. Note the corollary: the scheduler knows
 * nothing about leadership, so nothing here changes when it moves — the
 * triggers keep firing on every node either way. The log match flush is the
 * one job with no leadership check: each node counts its own log, so each
 * node writes its own rows.</p>
 *
 * <p>Stateful singleton (like {@link CollectorState}) because the scheduler
 * handle must be shared between the plugin lifecycle
 * ({@code SentinelServicePlugin.start()/stop()}) and the settings service,
 * which calls {@link #reschedule(SentinelSettings)} when an operator changes
 * the intervals. All lifecycle methods are {@code synchronized} — they are
 * rare, human-triggered operations, and serializing them removes every
 * start/stop/reschedule race outright.</p>
 *
 * <p>Misfire policy: the interval triggers use
 * {@code withMisfireHandlingInstructionNextWithRemainingCount} so that if
 * ticks are missed (thread pool saturated, clock jump, long GC pause) the
 * schedule simply resumes at the next slot rather than firing a burst of
 * catch-up ticks — a burst of collector ticks would write near-zero-delta
 * samples that distort volume baselines. The cron triggers use
 * {@code withMisfireHandlingInstructionDoNothing} for the same reason:
 * a missed rollup hour is backfilled by the next run's resume-from-latest-
 * bucket scan (see {@link ActivityRollupJob}), and a missed prune night is
 * covered by the next night's run.</p>
 */
public final class SentinelScheduler {

    private static final Logger log = LoggerFactory.getLogger(SentinelScheduler.class);

    private static final SentinelScheduler INSTANCE = new SentinelScheduler();

    /** Quartz group for every Sentinel job and trigger, so nothing collides with another plugin's keys. */
    private static final String GROUP = "sentinel";

    private static final String COLLECTOR_JOB = "activityCollector";
    private static final String COLLECTOR_TRIGGER = "activityCollectorTrigger";
    private static final String EVALUATOR_JOB = "triggerEvaluator";
    private static final String EVALUATOR_TRIGGER = "triggerEvaluatorTrigger";
    private static final String ROLLUP_JOB = "activityRollup";
    private static final String ROLLUP_TRIGGER = "activityRollupTrigger";
    private static final String PRUNE_JOB = "retentionPrune";
    private static final String PRUNE_TRIGGER = "retentionPruneTrigger";
    private static final String LOG_FLUSH_JOB = "logMatchFlush";
    private static final String LOG_FLUSH_TRIGGER = "logMatchFlushTrigger";

    /** Five past the hour — the rolled-up hour is fully closed and its last collector tick long written. */
    private static final String ROLLUP_CRON = "0 5 * * * ?";
    /** Daily at 03:30 — off-peak, offset from the engine Data Pruner's default window. */
    private static final String PRUNE_CRON = "0 30 3 * * ?";

    /** The live scheduler; null whenever the plugin is stopped. */
    private volatile Scheduler scheduler;

    /** Set while shutdown() waits for running jobs; a log flush then leaves its trigger alone. */
    private volatile boolean shuttingDown;

    /** Orders a flush's move to the stored interval with a settings save's reschedule. */
    private final Object logFlushLock = new Object();

    // Null during a collector schedule change. Published after Quartz returns,
    // because a trigger's startTime precedes its possibly delayed installation.
    private volatile Instant collectorCoverageSince;

    private SentinelScheduler() {
    }

    /** Returns the single shared instance (see class Javadoc for why this is a stateful singleton). */
    public static SentinelScheduler getInstance() {
        return INSTANCE;
    }

    /**
     * Returns the applied cadence only for observations from the current schedule,
     * or zero if it cannot be established. A cadence change or restart requires a
     * newly observed window; today's slower interval cannot excuse yesterday's
     * missing samples. The anchor preceding a window must pass this check too.
     * Do not synchronize with shutdown(), which waits for evaluator jobs.
     */
    public int getCollectorIntervalSeconds(Instant observationTime) {
        Instant since = collectorCoverageSince;
        Scheduler current = scheduler;
        if (current == null || since == null || observationTime == null
                || observationTime.isBefore(since)) return 0;
        try {
            int interval = collectorIntervalSeconds(current);
            // A concurrent reschedule must not pair its new interval with the old
            // boundary. Identity detects even two changes back to the same value.
            return since == collectorCoverageSince && current == scheduler ? interval : 0;
        } catch (SchedulerException | RuntimeException e) {
            log.warn("Cannot establish Sentinel collector cadence; deferring activity coverage", e);
            return 0;
        }
    }

    private static int collectorIntervalSeconds(Scheduler current) throws SchedulerException {
        return intervalSeconds(current, COLLECTOR_TRIGGER);
    }

    private static int intervalSeconds(Scheduler current, String triggerName) throws SchedulerException {
        Trigger trigger = current.getTrigger(TriggerKey.triggerKey(triggerName, GROUP));
        if (trigger instanceof SimpleTrigger interval) {
            long millis = interval.getRepeatInterval();
            if (millis > 0 && millis % 1000 == 0 && millis / 1000 <= Integer.MAX_VALUE) {
                return (int) (millis / 1000);
            }
        }
        return 0;
    }

    /**
     * Builds the private scheduler, registers all five jobs with triggers
     * derived from the given settings, and starts it. Called from
     * {@code SentinelServicePlugin.start()}.
     *
     * <p>Idempotence guard: if a scheduler is already live this logs and
     * returns rather than building a second one — {@code StdSchedulerFactory}
     * would otherwise hand back the existing instance by name and the job
     * registrations would fail on duplicate keys.</p>
     *
     * @param settings current settings supplying the collector/evaluator intervals
     * @throws RuntimeException wrapping any {@link SchedulerException}; the
     *         caller (plugin start) decides whether that is fatal — this
     *         class does not swallow a failure that means "no monitoring
     *         will ever run"
     */
    public synchronized void start(SentinelSettings settings) {
        shuttingDown = false;
        if (scheduler != null) {
            log.warn("Sentinel scheduler already started; ignoring duplicate start request");
            return;
        }
        try {
            Properties properties = new Properties();
            properties.setProperty("org.quartz.scheduler.instanceName", "SentinelScheduler");
            properties.setProperty("org.quartz.threadPool.threadCount", "5");
            properties.setProperty("org.quartz.scheduler.skipUpdateCheck", "true");

            StdSchedulerFactory factory = new StdSchedulerFactory();
            factory.initialize(properties);
            Scheduler newScheduler = factory.getScheduler();

            JobDetail collectorJob = durableJob(ActivityCollectorJob.class, COLLECTOR_JOB);
            newScheduler.scheduleJob(collectorJob,
                    intervalTrigger(COLLECTOR_TRIGGER, collectorJob, settings.getCollectorIntervalSeconds()));

            JobDetail evaluatorJob = durableJob(TriggerEvaluatorJob.class, EVALUATOR_JOB);
            newScheduler.scheduleJob(evaluatorJob,
                    intervalTrigger(EVALUATOR_TRIGGER, evaluatorJob, settings.getEvaluatorIntervalSeconds()));

            JobDetail logFlushJob = durableJob(LogMatchFlushJob.class, LOG_FLUSH_JOB);
            newScheduler.scheduleJob(logFlushJob,
                    intervalTrigger(LOG_FLUSH_TRIGGER, logFlushJob, settings.getCollectorIntervalSeconds()));

            JobDetail rollupJob = durableJob(ActivityRollupJob.class, ROLLUP_JOB);
            newScheduler.scheduleJob(rollupJob, cronTrigger(ROLLUP_TRIGGER, rollupJob, ROLLUP_CRON));

            JobDetail pruneJob = durableJob(RetentionPruneJob.class, PRUNE_JOB);
            newScheduler.scheduleJob(pruneJob, cronTrigger(PRUNE_TRIGGER, pruneJob, PRUNE_CRON));

            newScheduler.start();
            collectorCoverageSince = Instant.now();
            scheduler = newScheduler;

            log.info("Sentinel scheduler started (collector and log flush every {}s, evaluator every {}s, "
                            + "rollup cron '{}', prune cron '{}')",
                    settings.getCollectorIntervalSeconds(), settings.getEvaluatorIntervalSeconds(),
                    ROLLUP_CRON, PRUNE_CRON);
        } catch (SchedulerException e) {
            throw new RuntimeException("Failed to start the Sentinel scheduler", e);
        }
    }

    /**
     * Updates interval triggers in place to pick up changed collector
     * and evaluator intervals. Called by the settings service after a
     * successful settings update; the cron jobs are untouched because their
     * schedules are fixed by design, not operator-configurable. An unchanged
     * collector interval preserves its trigger and trusted observation window.
     * The log match flush follows the collector interval, and its trigger is
     * likewise replaced only when that interval changed.
     *
     * <p>{@code rescheduleJob} replaces the trigger atomically inside the
     * live scheduler — no job unregistration, no missed or doubled tick
     * beyond the interval change itself.</p>
     *
     * @param settings the just-persisted settings with the new intervals
     * @throws RuntimeException wrapping any {@link SchedulerException} so
     *         the settings API call that requested the change surfaces the
     *         failure instead of silently keeping the old intervals
     */
    public synchronized void reschedule(SentinelSettings settings) {
        if (scheduler == null) {
            log.warn("Sentinel scheduler not running; reschedule request ignored "
                    + "(the new intervals will apply at next plugin start)");
            return;
        }
        try {
            if (collectorIntervalSeconds(scheduler) != settings.getCollectorIntervalSeconds()) {
                collectorCoverageSince = null;
                try {
                    scheduler.rescheduleJob(TriggerKey.triggerKey(COLLECTOR_TRIGGER, GROUP),
                            intervalTrigger(COLLECTOR_TRIGGER,
                                    scheduler.getJobDetail(JobKey.jobKey(COLLECTOR_JOB, GROUP)),
                                    settings.getCollectorIntervalSeconds()));
                } finally {
                    // Even a throwing call may have installed the replacement.
                    // Readers still verify the actual trigger, and defer if unknown.
                    collectorCoverageSince = Instant.now();
                }
            }
            synchronized (logFlushLock) {
                if (intervalSeconds(scheduler, LOG_FLUSH_TRIGGER) != settings.getCollectorIntervalSeconds()) {
                    rescheduleLogFlush(scheduler, settings.getCollectorIntervalSeconds());
                }
            }
            scheduler.rescheduleJob(TriggerKey.triggerKey(EVALUATOR_TRIGGER, GROUP),
                    intervalTrigger(EVALUATOR_TRIGGER,
                            scheduler.getJobDetail(JobKey.jobKey(EVALUATOR_JOB, GROUP)),
                            settings.getEvaluatorIntervalSeconds()));

            log.info("Sentinel scheduler rescheduled (collector and log flush every {}s, evaluator every {}s)",
                    settings.getCollectorIntervalSeconds(), settings.getEvaluatorIntervalSeconds());
        } catch (SchedulerException e) {
            throw new RuntimeException("Failed to reschedule the Sentinel jobs", e);
        }
    }

    /**
     * Makes the log flush follow the stored collector interval. A settings
     * save reschedules only the node that served it; every node's flush calls
     * this on each run, so a node picks up a changed interval on its next
     * count run. The stored value is read under the same lock as the save's
     * reschedule, so a flush that read the settings before a save can't put
     * the old interval back. The new trigger first fires one interval from
     * now, not at once. Does nothing while the scheduler shuts down, and is
     * not synchronized on this object, because shutdown() holds that while it
     * waits for running jobs, this one included. Never throws.
     *
     * @param stored reads the stored collector interval, in seconds
     */
    public void followLogFlushInterval(IntSupplier stored) {
        Scheduler current = scheduler;
        if (current == null || shuttingDown) {
            return;
        }
        synchronized (logFlushLock) {
            try {
                int intervalSeconds = stored.getAsInt();
                if (intervalSeconds > 0 && !shuttingDown
                        && intervalSeconds(current, LOG_FLUSH_TRIGGER) != intervalSeconds) {
                    rescheduleLogFlush(current, intervalSeconds);
                    log.info("Sentinel log flush now runs every {}s, the stored collector interval",
                            intervalSeconds);
                }
            } catch (SchedulerException | RuntimeException e) {
                if (!shuttingDown) {
                    log.warn("Could not move the Sentinel log flush to the stored collector interval", e);
                }
            }
        }
    }

    /** Replaces the log flush trigger with one that first fires an interval from now. */
    private static void rescheduleLogFlush(Scheduler current, int intervalSeconds) throws SchedulerException {
        current.rescheduleJob(TriggerKey.triggerKey(LOG_FLUSH_TRIGGER, GROUP),
                TriggerBuilder.newTrigger()
                        .withIdentity(LOG_FLUSH_TRIGGER, GROUP)
                        .forJob(current.getJobDetail(JobKey.jobKey(LOG_FLUSH_JOB, GROUP)))
                        .startAt(Date.from(Instant.now().plusSeconds(intervalSeconds)))
                        .withSchedule(SimpleScheduleBuilder.repeatSecondlyForever(intervalSeconds)
                                .withMisfireHandlingInstructionNextWithRemainingCount())
                        .build());
    }

    /**
     * Shuts the scheduler down, waiting for any in-flight job to finish so a
     * half-written collector tick or rollup is never abandoned mid-insert,
     * then drops the handle so a later {@link #start(SentinelSettings)}
     * builds a fresh scheduler. Called from
     * {@code SentinelServicePlugin.stop()}.
     *
     * <p>Never throws: stop() runs during server shutdown/redeploy, where an
     * exception could interfere with the rest of the extension teardown; a
     * scheduler that failed to stop cleanly dies with the JVM anyway.</p>
     */
    public synchronized void shutdown() {
        if (scheduler == null) {
            return;
        }
        shuttingDown = true;
        try {
            scheduler.shutdown(true);
            log.info("Sentinel scheduler shut down");
        } catch (SchedulerException e) {
            log.warn("Failed to shut down the Sentinel scheduler cleanly", e);
        } finally {
            scheduler = null;
            collectorCoverageSince = null;
        }
    }

    /**
     * Builds a durable JobDetail in the sentinel group. Durable so the job
     * definition survives trigger replacement during
     * {@link #reschedule(SentinelSettings)} — a non-durable job is deleted
     * the moment it has no triggers, which would race the swap.
     */
    private static JobDetail durableJob(Class<? extends Job> jobClass, String name) {
        return JobBuilder.newJob(jobClass)
                .withIdentity(name, GROUP)
                .storeDurably()
                .build();
    }

    /**
     * Builds a fixed-interval trigger with the skip-missed-ticks misfire
     * policy (see class Javadoc for why bursts of catch-up ticks are
     * harmful here).
     */
    private static Trigger intervalTrigger(String name, JobDetail job, int intervalSeconds) {
        return TriggerBuilder.newTrigger()
                .withIdentity(name, GROUP)
                .forJob(job)
                .withSchedule(SimpleScheduleBuilder.repeatSecondlyForever(intervalSeconds)
                        .withMisfireHandlingInstructionNextWithRemainingCount())
                .build();
    }

    /** Builds a cron trigger with the do-nothing misfire policy (missed runs are backfilled or re-covered by the next run). */
    private static Trigger cronTrigger(String name, JobDetail job, String cronExpression) {
        return TriggerBuilder.newTrigger()
                .withIdentity(name, GROUP)
                .forJob(job)
                .withSchedule(CronScheduleBuilder.cronSchedule(cronExpression)
                        .withMisfireHandlingInstructionDoNothing())
                .build();
    }
}
