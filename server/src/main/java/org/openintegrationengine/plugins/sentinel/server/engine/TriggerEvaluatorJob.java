/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.engine;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mirth.connect.server.controllers.ConfigurationController;

import org.openintegrationengine.plugins.sentinel.server.alert.ActionDispatcher;
import org.openintegrationengine.plugins.sentinel.server.alert.AlertPayload;
import org.openintegrationengine.plugins.sentinel.server.alert.MatchedLines;
import org.openintegrationengine.plugins.sentinel.server.db.AlertEventRepository;
import org.openintegrationengine.plugins.sentinel.server.db.AlertLifecycleTransaction;
import org.openintegrationengine.plugins.sentinel.server.db.LeaseFence;
import org.openintegrationengine.plugins.sentinel.server.db.MonitorRepository;
import org.openintegrationengine.plugins.sentinel.server.db.NodeLeaseRepository;
import org.openintegrationengine.plugins.sentinel.server.db.TriggerStateRepository;
import org.openintegrationengine.plugins.sentinel.server.evaluate.AnomalyEvaluator;
import org.openintegrationengine.plugins.sentinel.server.evaluate.ChannelStateEvaluator;
import org.openintegrationengine.plugins.sentinel.server.evaluate.ConnectionStatusEvaluator;
import org.openintegrationengine.plugins.sentinel.server.evaluate.ErrorRateEvaluator;
import org.openintegrationengine.plugins.sentinel.server.evaluate.EvaluationOutcome;
import org.openintegrationengine.plugins.sentinel.server.evaluate.LogLateCounts;
import org.openintegrationengine.plugins.sentinel.server.evaluate.InactivityEvaluator;
import org.openintegrationengine.plugins.sentinel.server.evaluate.LowVolumeEvaluator;
import org.openintegrationengine.plugins.sentinel.server.evaluate.QueueDepthEvaluator;
import org.openintegrationengine.plugins.sentinel.server.log.LogMatchCounter;
import org.openintegrationengine.plugins.sentinel.server.log.LogNotifications;
import org.openintegrationengine.plugins.sentinel.server.service.SettingsService;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertEvent;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertStatus;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.MonitorKind;
import org.openintegrationengine.plugins.sentinel.shared.model.MonitorType;
import org.openintegrationengine.plugins.sentinel.shared.model.SentinelSettings;
import org.openintegrationengine.plugins.sentinel.shared.model.SubjectType;
import org.openintegrationengine.plugins.sentinel.shared.model.TriggerState;
import org.openintegrationengine.plugins.sentinel.shared.model.TriggerStatus;

/**
 * The evaluation tick: runs every enabled monitor against its resolved
 * channel scope, drives the per-trigger hysteresis state machine, opens and
 * resolves {@code sentinel_alert_event} rows, and hands notification-worthy
 * transitions to {@link ActionDispatcher}.
 *
 * <p>Orchestration per tick:</p>
 * <ol>
 *   <li>Load enabled monitors and order them so suppression dependencies
 *       ({@code suppressedByMonitorId}) are evaluated before their
 *       dependents — a dependent's at-creation suppression check reads the
 *       parent's trigger state, which must reflect <em>this</em> tick, not
 *       the previous one. Cycles (possible via direct DB edits even though
 *       MonitorService rejects them) degrade to natural order with a
 *       warning instead of dropping monitors.</li>
 *   <li>Resolve each monitor's scope to STARTED channels only — a paused
 *       channel's source is not polling, so evaluating INACTIVITY against it
 *       is a guaranteed false positive.</li>
 *   <li>Run the type-specific evaluator: one outcome per channel, except
 *       CONNECTION_STATUS which yields one per connector
 *       ({@code metadataId}) unless the monitor's {@code rollup} config
 *       collapses the channel to a single {@code null}-metadata outcome.
 *       A Log monitor skips scope resolution; {@link LogMonitorEvaluation}
 *       decides its outcome, for the server subject.</li>
 *   <li>Apply each outcome to its trigger state (see
 *       {@link #applyOutcome}).</li>
 *   <li>Auto-resolve open problems whose subject left the monitored set —
 *       whether that subject is a whole channel or one connector within it
 *       (see {@link #autoResolveDepartedTriggers}) — so neither an operator
 *       stopping a channel nor a deleted destination strands a stale PROBLEM
 *       row that no future tick would ever close.</li>
 * </ol>
 *
 * <p>Each monitor is wrapped in its own try/catch so one broken monitor (bad
 * config, DB hiccup on one query) cannot starve the rest of the tick; the
 * whole tick is additionally wrapped so nothing ever propagates into Quartz,
 * which would unschedule nothing but does log scary errors and skip
 * bookkeeping. Instantiated by Quartz per execution — the class is stateless
 * (all working state lives in the database and {@link CollectorState}), so
 * per-execution instantiation is free.</p>
 *
 * <p>{@code @DisallowConcurrentExecution} is load-bearing: a tick that
 * outlasts the evaluator interval (slow DB, synchronous SMTP/SNS sends
 * inside {@link ActionDispatcher}) would otherwise overlap the next tick on
 * one of the scheduler's spare threads — two concurrent read-modify-write
 * cycles over the same trigger rows can both cross the hysteresis threshold
 * and open duplicate alert events, one of which leaks open forever. The
 * misfire policy only covers the no-free-thread case, not overlap; this
 * annotation serializes executions per job while leaving the schedule
 * untouched.</p>
 */
@DisallowConcurrentExecution
public class TriggerEvaluatorJob implements Job {

    private static final Logger log = LoggerFactory.getLogger(TriggerEvaluatorJob.class);
    private static final PendingNotificationRetries notificationRetries = new PendingNotificationRetries();

    /**
     * Message used when a problem is auto-resolved because its channel left
     * the monitored set — surfaced in the resolution notification payload so
     * the operator knows the "resolution" is administrative, not a recovery.
     */
    private static final String CHANNEL_LEFT_MESSAGE = "Channel is no longer started";

    /**
     * Message used when a problem is auto-resolved because its <em>trigger
     * identity</em> left the monitored set while its channel stayed put — the
     * connector was deleted from the channel and redeployed, or the monitor's
     * CONNECTION_STATUS rollup was switched between per-connector and
     * per-channel. Distinct from {@link #CHANNEL_LEFT_MESSAGE} because the
     * operator response differs: a departed channel is usually intentional
     * and temporary, a departed connector means this problem's subject no
     * longer exists and will not come back on its own.
     */
    private static final String TRIGGER_LEFT_MESSAGE =
            "Connector no longer evaluated (removed, or monitor rollup changed)";

    /**
     * Message used when a CHANNEL_STATE problem is auto-resolved because its
     * channel left the monitor's <em>scope</em> — deleted from the server, or
     * removed from the group or tag the monitor names. That type evaluates
     * every channel in scope whatever state it is in, so unlike every other
     * type its channel cannot depart by being stopped; when one does depart,
     * the channel is genuinely gone and the operator should not be told it
     * merely stopped.
     */
    private static final String SCOPE_LEFT_MESSAGE =
            "Channel is no longer in this monitor's scope (deleted, or removed from the group/tag)";

    /**
     * Message used when a problem is auto-resolved because its subject kind
     * no longer matches its monitor's type. MonitorService refuses that type
     * change, so only a direct database edit gets here.
     */
    private static final String SUBJECT_KIND_CHANGED_MESSAGE =
            "Monitor kind changed between Log and Channel; this problem is no longer evaluated";

    /**
     * Quartz entry point. Catches {@link Throwable} deliberately: an
     * evaluator tick must never propagate anything into the scheduler
     * thread, and the next tick gets a fresh chance anyway.
     */
    @Override
    public void execute(JobExecutionContext context) {
        // The scheduler's first tick fires inside the plugin's start(), before
        // the engine deploys its channels. A tick then would send Channel
        // actions to channels that are not deployed yet, a failure that
        // completes the pending notification for good, and would judge every
        // channel as undeployed. The next tick tries again.
        if (!engineStarted()) {
            return;
        }
        // Every node schedules this job; only the lease holder runs it. Two
        // evaluators against one database would race read-modify-write on the
        // same trigger rows and can both open an alert for the same breach.
        // See SentinelLeadership — a JVM whose heartbeat has never started
        // (single node, tests) reports true, so this is inert unless a lease
        // is actually in play.
        LeaseFence fence = SentinelLeadership.captureFence();
        if (fence == null) {
            return;
        }
        try {
            runTick(Instant.now(), fence);
        } catch (Throwable t) {
            log.error("Sentinel trigger evaluator tick failed", t);
        }
    }

    /**
     * Whether the engine has finished starting. Mirth.startup() sets
     * STATUS_ENGINE_STARTING, starts the plugins, sets STATUS_INITIAL_DEPLOY
     * while it deploys the channels, and sets STATUS_OK after that deploy,
     * also when the deploy failed. getStatus(false) skips the engine's
     * database check and reports UNAVAILABLE once the engine has stopped.
     */
    private static boolean engineStarted() {
        try {
            return ConfigurationController.getInstance().getStatus(false) == ConfigurationController.STATUS_OK;
        } catch (Throwable t) {
            log.error("Could not read the engine's status; this Sentinel evaluator tick is skipped", t);
            return false;
        }
    }

    /**
     * One full evaluation pass at a single instant. {@code now} is fixed
     * once so every trigger in the tick judges the same windows and every
     * timestamp written this tick agrees.
     */
    private static void runTick(Instant now, LeaseFence fence) {
        List<Monitor> monitors = MonitorRepository.listMonitors(null, null, Boolean.TRUE, null);
        Supplier<SentinelSettings> settings = new TickLogWindowSettings();

        for (Monitor monitor : orderByDependency(monitors)) {
            if (!SentinelLeadership.recheckFence(fence)) return;
            try {
                evaluateMonitor(monitor, now, fence, settings);
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable t) {
                // One monitor's failure, an Error included, doesn't end the tick for the others.
                log.error("Evaluation failed for monitor {} ({})", monitor.getId(), monitor.getName(), t);
            }
        }

        retryPendingProblems(fence);
        if (!SentinelLeadership.recheckFence(fence)) {
            return;
        }
        retryPendingResolutions(fence);
        retryPendingNotifications(fence);
        CollectorState.getInstance().recordEvaluatorRun(now);
    }

    /**
     * Re-enqueues the durable opened-edge outbox independently of the enabled
     * monitor inventory. This is what lets a queue-dropped edge survive a
     * restart/failover or a monitor being disabled before its next ordinary
     * still-open evaluation.
     */
    private static void retryPendingProblems(LeaseFence fence) {
        for (AlertEvent event : AlertEventRepository.listPendingProblemAlertEvents()) {
            if (!SentinelLeadership.recheckFence(fence)) {
                return;
            }
            try {
                Monitor monitor = MonitorRepository.getMonitor(event.getMonitorId());
                if (event.getStatus() == AlertStatus.PROBLEM) {
                    ActionDispatcher.onRepeatCheck(
                            event, AlertPayload.of(event, monitor, "PROBLEM"));
                }
                // A resolved event is ordered by retryPendingResolutions:
                // its worker replays the pending problem edge first.
            } catch (Throwable t) {
                log.error("Failed to enqueue pending problem for alert event {}",
                        event.getId(), t);
            }
        }
    }

    /**
     * Re-enqueues the durable resolution outbox. A queue rejection, process
     * crash, policy-read failure, or partial fan-out leaves the row pending,
     * so the next evaluator tick reconstructs the one-shot edge from the
     * database instead of losing it in worker memory.
     */
    private static void retryPendingResolutions(LeaseFence fence) {
        for (AlertEvent event : AlertEventRepository.listPendingResolvedAlertEvents()) {
            if (!SentinelLeadership.recheckFence(fence)) {
                return;
            }
            try {
                Monitor monitor = MonitorRepository.getMonitor(event.getMonitorId());
                ActionDispatcher.onAlertResolved(
                        event, AlertPayload.of(event, monitor, "RESOLVED"));
            } catch (Throwable t) {
                log.error("Failed to enqueue pending resolution for alert event {}",
                        event.getId(), t);
            }
        }
    }

    private static void retryPendingNotifications(LeaseFence fence) {
        try {
            notificationRetries.retry(fence);
        } catch (RuntimeException failure) {
            log.error("Failed to read pending notifications", failure);
        }
    }

    /**
     * Pages the high-volume notification outbox after ordinary alert work is
     * queued. A sweep walks a fixed ID range so held rows cannot trap the
     * cursor at the oldest page or wait forever behind new arrivals.
     */
    static final class PendingNotificationRetries {
        // Two default producer flushes per page. Fast workers can free room
        // for follow-up pages, but one evaluator tick still has a fixed cap.
        private static final int PAGE_SIZE = 2 * (LogMatchCounter.MAX_OCCURRENCES + 1);
        private static final int MAX_PAGES = 4;
        private LeaseFence fence;
        private long after;
        private long through;
        // A sweep can resume its original range and one extension. Any further
        // arrivals can use spare pages in this tick only, so held rows get another turn.
        private enum Range { ORIGINAL, EXTENSION, SPARE }
        private Range range = Range.ORIGINAL;

        synchronized void retry(LeaseFence current) {
            if (!current.equals(fence) || range == Range.SPARE) {
                fence = current;
                finishSweep();
            }
            Range startedIn = range;
            for (int page = 0; page < MAX_PAGES; page++) {
                int limit = Math.min(PAGE_SIZE, ActionDispatcher.notificationRetryCapacity());
                if (limit == 0 || !SentinelLeadership.recheckFence(current)) {
                    return;
                }
                if (through == 0) {
                    through = AlertEventRepository.latestPendingNotificationId();
                    if (through == 0) {
                        return;
                    }
                }
                List<AlertEvent> events = AlertEventRepository.listPendingNotificationAlertEvents(after, through, limit);
                for (AlertEvent event : events) {
                    if (ActionDispatcher.notificationRetryCapacity() == 0 || !SentinelLeadership.recheckFence(current)) {
                        return;
                    }
                    try {
                        Monitor monitor = MonitorRepository.getMonitor(event.getMonitorId());
                        ActionDispatcher.onAlertOpened(event, AlertPayload.of(event, monitor, LogNotifications.EVENT_TYPE));
                    } catch (VirtualMachineError fatal) {
                        throw fatal;
                    } catch (Throwable failure) {
                        log.error("Failed to enqueue pending notification for alert event {}", event.getId(), failure);
                    }
                    after = event.getId();
                }
                if (events.size() < limit || after == through) {
                    // Cross at most one high-water mark per tick. A tick that
                    // resumed an extension still has its own spare page budget.
                    if (range != startedIn || page + 1 == MAX_PAGES) {
                        finishSweep();
                        return;
                    }
                    if (ActionDispatcher.notificationRetryCapacity() == 0
                            || !SentinelLeadership.recheckFence(current)) {
                        return;
                    }
                    long newest = AlertEventRepository.latestPendingNotificationId();
                    if (newest <= through) {
                        finishSweep();
                        return;
                    }
                    after = through;
                    through = newest;
                    range = range == Range.ORIGINAL ? Range.EXTENSION : Range.SPARE;
                }
            }
        }

        private void finishSweep() {
            after = 0;
            through = 0;
            range = Range.ORIGINAL;
        }
    }

    /**
     * Orders monitors so every monitor appears after the monitor it is
     * suppressed by (when that parent is itself in the enabled set — a
     * disabled or deleted parent is treated as no dependency, which also
     * matches how the suppression check fails open). Kahn-style repeated
     * sweeps rather than DFS: the list is small, and the sweep degrades
     * gracefully — if a cycle prevents progress, the acyclic prefix keeps
     * its correct order and only the cycle members are appended in natural
     * order with a warning.
     */
    // Package-private (not private) purely so tests can exercise the ordering rule directly.
    static List<Monitor> orderByDependency(List<Monitor> monitors) {
        Map<Integer, Monitor> byId = new HashMap<>();
        for (Monitor monitor : monitors) {
            byId.put(monitor.getId(), monitor);
        }

        List<Monitor> ordered = new ArrayList<>(monitors.size());
        Set<Integer> placed = new HashSet<>();
        List<Monitor> remaining = new ArrayList<>(monitors);

        boolean progressed = true;
        while (!remaining.isEmpty() && progressed) {
            progressed = false;
            Iterator<Monitor> it = remaining.iterator();
            while (it.hasNext()) {
                Monitor monitor = it.next();
                Integer parentId = monitor.getSuppressedByMonitorId();
                if (parentId == null || !byId.containsKey(parentId) || placed.contains(parentId)) {
                    ordered.add(monitor);
                    placed.add(monitor.getId());
                    it.remove();
                    progressed = true;
                }
            }
        }

        if (!remaining.isEmpty()) {
            List<Integer> cycleIds = new ArrayList<>();
            for (Monitor monitor : remaining) {
                cycleIds.add(monitor.getId());
            }
            log.warn("Suppression dependency cycle among monitors {}; evaluating them in natural order",
                    cycleIds);
            ordered.addAll(remaining);
        }
        return ordered;
    }

    /**
     * Evaluates one monitor: runs its evaluator over every started channel in
     * scope, then sweeps its existing trigger states for subjects that left
     * the monitored set.
     *
     * <p>Along the way it records which {@code (channelId, metadataId)}
     * identities this pass actually reached a <em>conclusion</em> about, and
     * hands that to {@link #autoResolveDepartedTriggers}. Trigger state is
     * keyed on that pair, so nothing but the pass itself knows which rows are
     * still backed by something real: the evaluator simply stops returning a
     * metadata id when its connector is gone, and without this record no
     * later tick would ever revisit the row.</p>
     *
     * <p>Only conclusive outcomes (OK/BREACH) are recorded. An
     * INSUFFICIENT_DATA outcome means the evaluator could not judge the
     * channel at all — the CONNECTION_STATUS evaluator returns exactly that
     * when {@link CollectorState} holds no observations, which is the normal
     * state for a while after a plugin restart. Treating "no observations
     * yet" as "these connectors no longer exist" would mass-resolve every
     * open connector problem on restart, so an inconclusive channel grants
     * the sweep no authority over its rows, exactly as INSUFFICIENT_DATA
     * grants {@link #applyOutcome} no authority to resolve an open alert.</p>
     */
    static void evaluateMonitor(Monitor monitor, Instant now) {
        evaluateMonitor(monitor, now, SentinelLeadership.captureFence(), new TickLogWindowSettings());
    }

    /** Shares one read, including a failed read, among the Log windows in an evaluator tick. */
    private static final class TickLogWindowSettings implements Supplier<SentinelSettings> {
        private boolean read;
        private SentinelSettings settings;

        @Override
        public SentinelSettings get() {
            if (!read) {
                read = true;
                try {
                    settings = SettingsService.readLogWindowSettings();
                } catch (RuntimeException unavailable) {
                    log.warn("Could not read Sentinel's Log window settings; skipping window evaluation this tick",
                            unavailable);
                }
            }
            return settings;
        }
    }

    private static void evaluateMonitor(Monitor monitor, Instant now, LeaseFence fence,
            Supplier<SentinelSettings> settings) {
        // A Log monitor has one subject and no channel scope; the sweep then
        // closes only rows of the wrong kind.
        if (monitor.getMonitorType().kind() == MonitorKind.LOG) {
            if (!SentinelLeadership.holdsFence(fence)) return;
            LogMonitorEvaluation.evaluate(monitor, now, fence, settings);
            autoResolveDepartedTriggers(monitor, Set.of(), null, Map.of(), now, fence);
            return;
        }
        // State monitors include undeployed channels. Connector monitors use
        // the shared deployment inventory, including paused and remote-only
        // channels. Activity monitors retain their started-channel gate.
        boolean watchesState = monitor.getMonitorType() == MonitorType.CHANNEL_STATE;
        boolean watchesConnections = monitor.getMonitorType() == MonitorType.CONNECTION_STATUS;
        Set<String> deployedChannels = watchesConnections
                ? NodeLeaseRepository.listActiveDeployedChannelIds() : Set.of();
        List<ScopeResolver.ChannelTarget> targets;
        Set<String> scopedChannelIds = new HashSet<>();
        Set<String> unresolvedChannelIds;
        if (watchesState || watchesConnections) {
            ScopeResolver.ChannelResolution resolution =
                    ScopeResolver.resolveScopedChannelSet(monitor);
            List<ScopeResolver.ChannelTarget> scopedTargets = resolution.targets;
            unresolvedChannelIds = resolution.unresolvedChannelIds;
            for (ScopeResolver.ChannelTarget target : scopedTargets) {
                scopedChannelIds.add(target.channelId);
            }
            scopedChannelIds.addAll(unresolvedChannelIds);
            if (watchesConnections) {
                targets = new ArrayList<>();
                for (ScopeResolver.ChannelTarget target : scopedTargets) {
                    try {
                        if (deployedChannels.contains(target.channelId)) {
                            targets.add(target);
                        }
                    } catch (Exception e) {
                        // Target discovery is part of evaluating this channel.
                        // Retain it in scopedChannelIds so the later departure
                        // sweep has no authority over its alerts, but do not
                        // let one corrupt runtime entry starve healthy peers.
                        log.error("Failed to resolve runtime state for monitor {} channel {}",
                                monitor.getId(), target.channelId, e);
                    }
                }
            } else {
                targets = scopedTargets;
            }
        } else {
            ScopeResolver.ChannelResolution resolution =
                    ScopeResolver.resolveStartedChannelSet(monitor);
            targets = resolution.targets;
            unresolvedChannelIds = resolution.unresolvedChannelIds;
        }

        Set<String> targetChannelIds = new HashSet<>(unresolvedChannelIds);
        for (ScopeResolver.ChannelTarget target : targets) {
            targetChannelIds.add(target.channelId);
            if (!watchesConnections) {
                scopedChannelIds.add(target.channelId);
            }
        }

        // channelId -> identities proven current this tick (a single null for
        // channel rollup). A channel absent from this map was not safely
        // inventoried/evaluated at all — see the Javadoc.
        Map<String, Set<Integer>> evaluatedTriggers = new HashMap<>();

        if (watchesConnections) {
            for (ScopeResolver.ChannelTarget target : targets) {
                if (!SentinelLeadership.holdsFence(fence)) return;
                try {
                    ConnectionStatusEvaluator.ChannelEvaluation channelEvaluation =
                            ConnectionStatusEvaluator.evaluateChannel(monitor, target.channelId, now);
                    Set<Integer> currentIdentities = new HashSet<>();
                    boolean channelRollup = false;
                    for (ConnectionStatusEvaluator.ConnectorEvaluation evaluation
                            : channelEvaluation.evaluations) {
                        applyOutcome(monitor, target.channelId, evaluation.metadataId, evaluation.outcome, now, fence);
                        if (evaluation.metadataId == null) {
                            channelRollup = true;
                        }
                    }
                    if (channelRollup) {
                        currentIdentities.add(null);
                    } else {
                        currentIdentities.addAll(channelEvaluation.currentMetadataIds);
                    }
                    // Inventory certainty is independent of state sufficiency:
                    // even when no current connector has emitted a state, ids
                    // absent from this action-time snapshot have conclusively
                    // departed and their old alerts may be closed.
                    evaluatedTriggers.put(target.channelId, currentIdentities);
                } catch (Exception e) {
                    // A database/config/runtime failure for one channel must
                    // neither starve later channels nor authorize the
                    // departure sweep to prune the failed channel's rows.
                    evaluatedTriggers.remove(target.channelId);
                    log.error("Evaluation failed for monitor {} channel {}",
                            monitor.getId(), target.channelId, e);
                }
            }
        } else {
            for (ScopeResolver.ChannelTarget target : targets) {
                if (!SentinelLeadership.holdsFence(fence)) return;
                try {
                    EvaluationOutcome outcome;
                    switch (monitor.getMonitorType()) {
                        case INACTIVITY:
                            outcome = InactivityEvaluator.evaluate(monitor, target.channelId, now);
                            break;
                        case LOW_VOLUME:
                            outcome = LowVolumeEvaluator.evaluate(monitor, target.channelId, now);
                            break;
                        case ANOMALY:
                            outcome = AnomalyEvaluator.evaluate(monitor, target.channelId, now);
                            break;
                        case ERROR_RATE:
                            outcome = ErrorRateEvaluator.evaluate(monitor, target.channelId, now);
                            break;
                        case QUEUE_DEPTH:
                            outcome = QueueDepthEvaluator.evaluate(monitor, target.channelId, now);
                            break;
                        case CHANNEL_STATE:
                            outcome = ChannelStateEvaluator.evaluate(monitor, target.channelId,
                                    ScopeResolver.channelState(target.channelId), now);
                            break;
                        default:
                            // Recording nothing here is load-bearing: a type this
                            // build does not understand (a newer monitor type on
                            // an older jar) leaves the channel inconclusive, so
                            // the sweep leaves its problems alone rather than
                            // administratively closing real alerts over a gap in
                            // this switch.
                            log.warn("Monitor {} has unhandled type {}; skipping",
                                    monitor.getId(), monitor.getMonitorType());
                            continue;
                    }
                    applyOutcome(monitor, target.channelId, null, outcome, now, fence);
                    recordEvaluated(evaluatedTriggers, target.channelId, null, outcome);
                } catch (Exception e) {
                    evaluatedTriggers.remove(target.channelId);
                    log.error("Evaluation failed for monitor {} channel {}",
                            monitor.getId(), target.channelId, e);
                }
            }
        }

        autoResolveDepartedTriggers(monitor, targetChannelIds, scopedChannelIds, evaluatedTriggers, now, fence);
    }

    /**
     * Records one conclusively evaluated {@code (channelId, metadataId)} pair
     * for the departure sweep; inconclusive outcomes are deliberately dropped
     * (see {@link #evaluateMonitor}).
     */
    private static void recordEvaluated(Map<String, Set<Integer>> evaluatedTriggers, String channelId,
            Integer metadataId, EvaluationOutcome outcome) {
        if (outcome.getResult() == EvaluationOutcome.Result.INSUFFICIENT_DATA) {
            return;
        }
        // HashSet, not Set.of: a channel-level trigger's metadata id is null,
        // which the immutable factories reject on both add and contains.
        evaluatedTriggers.computeIfAbsent(channelId, id -> new HashSet<>()).add(metadataId);
    }

    /**
     * The per-trigger state machine. First sight of a {@code (monitor,
     * channel, metadataId)} triple creates its row starting from
     * INSUFFICIENT_DATA, then this tick's outcome is applied to it, so a
     * first-ever BREACH with {@code minConsecutiveBreaches = 1} opens an
     * alert immediately — no warm-up tick is lost.
     *
     * <ul>
     *   <li><b>BREACH</b> — increments the consecutive-breach counter. On
     *       reaching the hysteresis threshold from a non-PROBLEM state, opens
     *       an alert event and its durable pending notification. Current
     *       policy gates dispatch. While already PROBLEM, runs the
     *       still-open pass instead (see
     *       {@link #stillOpenPass(Monitor, TriggerState, List)}).</li>
     *   <li><b>OK</b> — resolves any open alert (also covering the
     *       PROBLEM → INSUFFICIENT_DATA → OK path, where the state is no
     *       longer PROBLEM but an alert is still open) and settles the state
     *       to OK.</li>
     *   <li><b>INSUFFICIENT_DATA</b> — parks the state, resetting the breach
     *       counter, but deliberately leaves any open alert untouched: a
     *       transient data gap (collector restart, baseline aging out) is
     *       not evidence the underlying problem recovered, and
     *       resolve-then-reopen flapping would double-notify. The alert
     *       resolves on the next confirmed OK, and until then it still gets
     *       the still-open pass — see {@link #onInsufficientData}.</li>
     * </ul>
     */
    static void applyOutcome(Monitor monitor, String channelId, Integer metadataId,
            EvaluationOutcome outcome, Instant now) {
        applyOutcome(monitor, channelId, metadataId, outcome, now, SentinelLeadership.captureFence());
    }

    static void applyOutcome(Monitor monitor, String channelId, Integer metadataId,
            EvaluationOutcome outcome, Instant now, LeaseFence fence) {
        AlertLifecycleTransaction.execute(fence, afterCommit ->
                applyOutcomeInTransaction(monitor, channelId, metadataId, outcome, now, afterCommit));
    }

    /** The same state machine for any subject; the server subject has no channel or metadata id. */
    static void applyOutcome(Monitor monitor, ProblemSubject subject, Integer metadataId,
            EvaluationOutcome outcome, Instant now, LeaseFence fence) {
        AlertLifecycleTransaction.execute(fence, afterCommit ->
                applyOutcomeInTransaction(monitor, subject, metadataId, outcome, now, afterCommit));
    }

    private static void applyOutcomeInTransaction(Monitor monitor, String channelId, Integer metadataId,
            EvaluationOutcome outcome, Instant now, List<Runnable> afterCommit) {
        applyOutcomeInTransaction(monitor, ProblemSubject.channel(channelId), metadataId, outcome, now, afterCommit);
    }

    private static void applyOutcomeInTransaction(Monitor monitor, ProblemSubject subject, Integer metadataId,
            EvaluationOutcome outcome, Instant now, List<Runnable> afterCommit) {
        TriggerState state = subject.loadTriggerState(monitor.getId(), metadataId);
        boolean isNew = state == null;
        if (isNew) {
            state = new TriggerState();
            state.setMonitorId(monitor.getId());
            state.setSubjectType(subject.type());
            state.setChannelId(subject.channelId());
            state.setMetadataId(metadataId);
            state.setState(TriggerStatus.INSUFFICIENT_DATA);
            state.setConsecutiveBreachCount(0);
            state.setLastChangeTime(now);
        }

        switch (outcome.getResult()) {
            case BREACH:
                onBreach(monitor, state, subject, metadataId, outcome, now, afterCommit);
                break;
            case OK:
                if (LogMonitorEvaluation.keepsOpen(monitor, state, now)) {
                    onHeldOpen(monitor, state, now, afterCommit);
                } else {
                    onOk(monitor, state, now, afterCommit);
                }
                break;
            case INSUFFICIENT_DATA:
                if (LogMonitorEvaluation.timedOut(monitor, state, now)) {
                    resolveOpenAlert(monitor, state, null, now, afterCommit);
                }
                onInsufficientData(monitor, state, now, afterCommit);
                break;
        }

        state.setLastEvaluatedTime(now);
        state.setLastValueJson(subject.isServer()
                ? MatchedLines.strip(outcome.getValueJson()) : outcome.getValueJson());
        if (isNew) {
            TriggerStateRepository.insertTriggerState(state);
        } else {
            TriggerStateRepository.updateTriggerState(state);
        }
    }

    /** BREACH branch of {@link #applyOutcome} — see its Javadoc. */
    private static void onBreach(Monitor monitor, TriggerState state, ProblemSubject subject,
            Integer metadataId, EvaluationOutcome outcome, Instant now, List<Runnable> afterCommit) {
        int required = Math.max(1, monitor.getMinConsecutiveBreaches());
        if (state.getState() == TriggerStatus.PROBLEM) {
            AlertEvent open = state.getOpenAlertEventId() == null ? null
                    : AlertEventRepository.getAlertEvent(state.getOpenAlertEventId());
            if (open != null && open.getStatus() == AlertStatus.PROBLEM) {
                LogMonitorEvaluation.addTo(monitor, state, outcome);
                stillOpenPass(monitor, state, afterCommit);
                return;
            }
            // A manual reset may have failed or raced this evaluator. Rebuild
            // hysteresis from this observation instead of staying blind forever.
            state.setState(TriggerStatus.OK);
            state.setConsecutiveBreachCount(0);
            state.setOpenAlertEventId(null);
            state.setLastChangeTime(now);
        }
        // A Log problem held open by its clear mode (trigger OK or
        // INSUFFICIENT_DATA) is still open, so this breach is its last breach
        // whether or not enough breaches have been counted to adopt it again.
        // Otherwise a timed problem clears counting from an older breach.
        LogMonitorEvaluation.addTo(monitor, state, outcome);
        state.setConsecutiveBreachCount(state.getConsecutiveBreachCount() + 1);

        if (state.getConsecutiveBreachCount() < required) {
            if (subject.isServer()) {
                // A retained Log problem still gets repeats and escalation while the breach count rebuilds.
                stillOpenPass(monitor, state, afterCommit);
            }
            return; // hysteresis still counting; no transition yet
        }

        // Re-breach after a PROBLEM -> INSUFFICIENT_DATA gap: onInsufficientData
        // deliberately retains the open alert (a data gap is not a recovery).
        // If that alert is still open, this breach is the SAME problem — adopt
        // it instead of inserting a second event. Opening a new one here would
        // orphan the retained row forever (every resolve path follows
        // openAlertEventId, which is about to be overwritten) and double-notify
        // the operator. A retained id pointing at a resolved event (a failed manual
        // reset can leave the id stale) falls through to a fresh open.
        if (state.getOpenAlertEventId() != null) {
            AlertEvent retained = AlertEventRepository.getAlertEvent(state.getOpenAlertEventId());
            if (retained != null && retained.getStatus() == AlertStatus.PROBLEM) {
                state.setState(TriggerStatus.PROBLEM);
                state.setLastChangeTime(now);
                // This breach has already updated it, before the threshold.
                stillOpenPass(monitor, state, afterCommit);
                return;
            }
        }

        // Persist the opening edge with its trigger. Current notification
        // policy is rechecked by the worker, including after maintenance ends.
        boolean suppressed = NotificationSuppression.isSuppressed(monitor, subject, now);

        AlertEvent event = new AlertEvent();
        event.setMonitorId(monitor.getId());
        event.setSubjectType(subject.type());
        event.setChannelId(subject.channelId());
        event.setMetadataId(metadataId);
        event.setSeverity(monitor.getSeverity());
        event.setStatus(AlertStatus.PROBLEM);
        event.setMessage(outcome.getMessage());
        event.setOpenedTime(now);
        event.setDetailsJson(monitor.getMonitorType() == MonitorType.LOG_EVENTS
                ? LogLateCounts.alertDetails(outcome.getValueJson()) : outcome.getValueJson());
        event.setSuppressed(suppressed);
        event.setProblemPending(true);
        AlertEventRepository.insertAlertEvent(event);

        state.setOpenAlertEventId(event.getId());
        state.setState(TriggerStatus.PROBLEM);
        state.setLastChangeTime(now);

        afterCommit.add(() -> ActionDispatcher.onAlertOpened(event, AlertPayload.of(event, monitor, "PROBLEM")));
    }

    /** OK branch of {@link #applyOutcome} — see its Javadoc. */
    private static void onOk(Monitor monitor, TriggerState state, Instant now, List<Runnable> afterCommit) {
        if (state.getOpenAlertEventId() != null) {
            resolveOpenAlert(monitor, state, null, now, afterCommit);
        }
        if (state.getState() != TriggerStatus.OK) {
            state.setLastChangeTime(now);
        }
        state.setState(TriggerStatus.OK);
        state.setConsecutiveBreachCount(0);
    }

    /** OK, but a Log problem a person or a timeout clears stays open and keeps its still-open pass. */
    private static void onHeldOpen(Monitor monitor, TriggerState state, Instant now, List<Runnable> afterCommit) {
        if (state.getState() != TriggerStatus.OK) {
            state.setLastChangeTime(now);
        }
        state.setState(TriggerStatus.OK);
        state.setConsecutiveBreachCount(0);
        stillOpenPass(monitor, state, afterCommit);
    }

    /**
     * INSUFFICIENT_DATA branch of {@link #applyOutcome} — see its Javadoc.
     *
     * <p>The still-open pass runs here too, and that is load-bearing rather
     * than incidental. A retained alert is an alert that is still open, and
     * the passage of time is the only input its repeat interval and its
     * escalation threshold have: a problem that stops being measurable — the
     * collector restarted, the baseline aged out, the channel went quiet in a
     * way the evaluator cannot judge — must not also stop being re-notified
     * and must not become un-escalatable. Before this, escalation was reachable
     * only on ticks that produced a fresh BREACH, so exactly the outages that
     * blind the evaluator were the ones that could never escalate.</p>
     *
     * <p>This cannot over-notify: the pass is paced entirely by the dispatch
     * log, so a data gap contributes ticks, not notifications.</p>
     */
    private static void onInsufficientData(Monitor monitor, TriggerState state, Instant now, List<Runnable> afterCommit) {
        if (state.getState() != TriggerStatus.INSUFFICIENT_DATA) {
            state.setLastChangeTime(now);
        }
        state.setState(TriggerStatus.INSUFFICIENT_DATA);
        state.setConsecutiveBreachCount(0);
        // openAlertEventId intentionally retained — see applyOutcome Javadoc.
        stillOpenPass(monitor, state, afterCommit);
    }

    /**
     * A tick that judged nothing new, for a Log monitor whose counts haven't
     * moved: no breach or OK is counted, but an open problem still gets its
     * still-open pass (repeats and escalation), and one that clears after a
     * set time clears when that time is up. Its trigger then reads as the
     * last judged verdict did: OK after an OK, otherwise no data.
     */
    static void stillOpen(Monitor monitor, ProblemSubject subject, Instant now, LeaseFence fence) {
        AlertLifecycleTransaction.execute(fence, afterCommit -> {
            TriggerState state = subject.loadTriggerState(monitor.getId(), null);
            if (state == null || state.getOpenAlertEventId() == null) {
                return;
            }
            if (!LogMonitorEvaluation.timedOut(monitor, state, now)) {
                stillOpenPass(monitor, state, afterCommit);
                return;
            }
            resolveOpenAlert(monitor, state, null, now, afterCommit);
            TriggerStatus next = "OK".equals(LogMonitorEvaluation.valueField(state.getLastValueJson(), "verdict"))
                    ? TriggerStatus.OK : TriggerStatus.INSUFFICIENT_DATA;
            if (state.getState() != next) {
                state.setLastChangeTime(now);
            }
            state.setState(next);
            state.setConsecutiveBreachCount(0);
            TriggerStateRepository.updateTriggerState(state);
        });
    }

    /**
     * The still-open pass for a trigger holding an open alert: hands the event
     * to {@link ActionDispatcher#onRepeatCheck}, which drives both
     * re-notification of the same action ({@code repeatIntervalSeconds}) and
     * escalation to a different one ({@code escalateAfterSeconds} /
     * {@code escalateToActionId}).
     *
     * <p>Suppressed alerts also reach the worker: it rechecks current policy
     * so an incident can notify after maintenance ends. A state whose retained
     * {@code openAlertEventId} points at an already-resolved event (a failed manual
     * reset can leave the id stale) contributes nothing.</p>
     *
     * <p>Cheap by construction: one event read, then an enqueue. Every
     * decision about whether to actually notify — the log read, the ceiling,
     * the chain walk — happens on the dispatch pool, never on this thread.</p>
     */
    private static void stillOpenPass(Monitor monitor, TriggerState state, List<Runnable> afterCommit) {
        if (state.getOpenAlertEventId() == null) {
            return;
        }
        AlertEvent open = AlertEventRepository.getAlertEvent(state.getOpenAlertEventId());
        if (open != null && open.getStatus() == AlertStatus.PROBLEM) {
            afterCommit.add(() -> ActionDispatcher.onRepeatCheck(open, AlertPayload.of(open, monitor, "PROBLEM")));
        }
    }

    /**
     * Resolves the trigger's open alert event and dispatches the resolution
     * through the durable pending edge. The worker checks current policy and
     * prior problem deliveries before announcing recovery. {@code overrideMessage}, when
     * set, replaces the message in the outgoing notification payload only:
     * the stored row keeps its original opening message (the update
     * statement does not touch the message column), which is what the
     * problem history should show.
     */
    static void resolveOpenAlert(Monitor monitor, TriggerState state,
            String overrideMessage, Instant now, List<Runnable> afterCommit) {
        AlertEvent event = AlertEventRepository.getAlertEvent(state.getOpenAlertEventId());
        if (event != null && event.getStatus() == AlertStatus.PROBLEM) {
            event.setStatus(AlertStatus.RESOLVED);
            event.setResolvedTime(now);
            event.setResolutionPending(true);
            boolean resolved = AlertEventRepository.resolveAlertEvent(event);

            if (resolved) {
                if (overrideMessage != null) {
                    event.setMessage(overrideMessage);
                }
                afterCommit.add(() -> ActionDispatcher.onAlertResolved(event, AlertPayload.of(event, monitor, "RESOLVED")));
            }
        }
        state.setOpenAlertEventId(null);
    }

    /**
     * Auto-resolves open problems whose subject left the monitored set.
     * Trigger state is keyed on {@code (monitorId, channelId, metadataId)},
     * and a subject can depart at either level, so this sweep asks two
     * questions in order.
     *
     * <p><b>Did the channel depart?</b> For activity-based monitors
     * (INACTIVITY/LOW_VOLUME/ANOMALY/ERROR_RATE/QUEUE_DEPTH) "departed" means
     * no longer in this tick's STARTED targets — a stopped or paused channel
     * cannot meaningfully be inactive, low-volume or erroring, and its queue
     * is nobody's to drain, so its problem is administratively closed. For CONNECTION_STATUS "departed" means
     * undeployed: a merely paused channel's connectors still hold real
     * connection state worth keeping open, so only undeployment (which
     * destroys the connectors) closes those problems. That distinction is
     * deliberate and is preserved verbatim here.</p>
     *
     * <p><b>Did this trigger identity depart from a channel that stayed?</b>
     * If the channel is still present <em>and</em> was conclusively evaluated
     * this tick, a missing metadata id may indicate departure or a rollup
     * change. Within connector rollup we also verify that the id is absent
     * from the deployed channel: a partial set of observations after restart
     * cannot establish removal on its own. Two departure cases are:</p>
     *
     * <ul>
     *   <li>A destination connector was deleted from the channel and the
     *       channel redeployed. {@code CollectorState.retainConnectorStates}
     *       prunes it from memory and the evaluator stops returning that
     *       metadata id — so before this sweep existed, its open problem
     *       stayed open forever, clearable only by manual resolve. That bug
     *       predates rollup entirely.</li>
     *   <li>A CONNECTION_STATUS monitor's {@code rollup} was switched. The
     *       old shape's rows (per-connector ids, or the channel-level null)
     *       stop being evaluated the moment the new shape takes over. Closing
     *       them here makes the toggle self-healing on the next tick, which
     *       is why {@code MonitorService.update} needs no migration logic for
     *       the rollup key.</li>
     * </ul>
     *
     * <p>The "conclusively evaluated" qualifier is what keeps this safe: a
     * channel absent from {@code evaluatedTriggers} was never judged, so none
     * of its rows are pruned — see {@link #evaluateMonitor}.</p>
     *
     * <p>First, a row whose subject kind differs from the monitor's is closed
     * with {@link #SUBJECT_KIND_CHANGED_MESSAGE}, and a server row on a server
     * monitor never departs. Each row is judged on its own, so the listing's
     * order (NULL channel ids sort differently by vendor) does not matter.</p>
     *
     * @param evaluatedTriggers channel id to the metadata ids conclusively
     *                          evaluated for it this tick
     */
    private static void autoResolveDepartedTriggers(Monitor monitor, Set<String> targetChannelIds,
            Map<String, Set<Integer>> evaluatedTriggers, Instant now) {
        autoResolveDepartedTriggers(monitor, targetChannelIds, null, evaluatedTriggers, now,
                SentinelLeadership.captureFence());
    }

    private static void autoResolveDepartedTriggers(Monitor monitor, Set<String> targetChannelIds,
            Set<String> scopedChannelIds, Map<String, Set<Integer>> evaluatedTriggers, Instant now,
            LeaseFence fence) {
        List<TriggerState> states = TriggerStateRepository.listTriggerStatesByMonitor(monitor.getId());
        if (states.isEmpty()) {
            return;
        }

        boolean watchesConnections = monitor.getMonitorType() == MonitorType.CONNECTION_STATUS;
        Set<String> deployedChannels = watchesConnections
                ? NodeLeaseRepository.listActiveDeployedChannelIds() : Set.of();
        SubjectType monitorKind = ProblemSubject.forMonitor(monitor, null).type();

        for (TriggerState state : states) {
            if (!SentinelLeadership.holdsFence(fence)) return;
            // INSUFFICIENT_DATA deliberately retains open alerts. Departure
            // cleanup follows that reference, not the last evaluation result.
            if (state.getOpenAlertEventId() == null) {
                continue;
            }
            ProblemSubject subject = ProblemSubject.of(state);
            boolean kindChanged = subject.type() != monitorKind;
            if (!kindChanged && subject.isServer()) {
                continue; // evaluated every tick; the server cannot leave its monitor
            }

            boolean channelDeparted;
            if (kindChanged) {
                channelDeparted = false; // not asked: the message below says why it closes
            } else if (monitor.getMonitorType() == MonitorType.CONNECTION_STATUS) {
                channelDeparted = (scopedChannelIds != null && !scopedChannelIds.contains(state.getChannelId()))
                        || !deployedChannels.contains(state.getChannelId());
            } else {
                channelDeparted = !targetChannelIds.contains(state.getChannelId());
            }

            String message;
            if (kindChanged) {
                message = SUBJECT_KIND_CHANGED_MESSAGE;
            } else if (channelDeparted) {
                // "No longer started" is the right words for every type whose
                // targets are the started channels. For CHANNEL_STATE it would
                // be exactly backwards — not started is what that monitor is
                // FOR, and its targets are every channel in scope, so the only
                // way one of them departs is that the channel was deleted or
                // left the group/tag the monitor names.
                message = monitor.getMonitorType() == MonitorType.CHANNEL_STATE
                        ? SCOPE_LEFT_MESSAGE
                        : CHANNEL_LEFT_MESSAGE;
            } else {
                Set<Integer> evaluated = evaluatedTriggers.get(state.getChannelId());
                if (evaluated == null || evaluated.contains(state.getMetadataId())) {
                    continue; // channel not judged this tick, or this row still is
                }
                if (monitor.getMonitorType() == MonitorType.CONNECTION_STATUS
                        && state.getMetadataId() != null && !evaluated.contains(null)) {
                    // Observations can repopulate one connector at a time after
                    // restart. Missing telemetry is not connector removal. A
                    // null evaluated id instead proves a CHANNEL rollup change.
                    try {
                        if (NodeLeaseRepository.listActiveConnectorNodes(state.getChannelId())
                                .containsKey(state.getMetadataId())) {
                            continue;
                        }
                    } catch (Exception e) {
                        log.warn("Cannot verify connector departure for channel {}; retaining alert {}",
                                state.getChannelId(), state.getOpenAlertEventId(), e);
                        continue;
                    }
                }
                message = TRIGGER_LEFT_MESSAGE;
            }

            AlertLifecycleTransaction.execute(fence, afterCommit -> {
                TriggerState current = subject.loadTriggerState(monitor.getId(), state.getMetadataId());
                if (current == null || !java.util.Objects.equals(
                        current.getOpenAlertEventId(), state.getOpenAlertEventId())) {
                    return;
                }
                // Deployment inventory may have changed since target discovery.
                // Recheck a proposed undeployment inside the fenced transaction.
                if (watchesConnections && !kindChanged && !deployedChannels.contains(state.getChannelId())
                        && NodeLeaseRepository.listActiveDeployedChannelIds().contains(state.getChannelId())) {
                    return;
                }
                if (watchesConnections && TRIGGER_LEFT_MESSAGE.equals(message)
                        && state.getMetadataId() != null
                        && !evaluatedTriggers.getOrDefault(state.getChannelId(), java.util.Collections.emptySet()).contains(null)
                        && NodeLeaseRepository.listActiveConnectorNodes(state.getChannelId())
                                .containsKey(state.getMetadataId())) {
                    return;
                }
                resolveOpenAlert(monitor, current, message, now, afterCommit);
                // INSUFFICIENT_DATA, not OK: nothing was measured — the subject
                // simply stopped being measurable. If it comes back, evaluation
                // begins fresh rather than trusting a synthetic OK.
                current.setState(TriggerStatus.INSUFFICIENT_DATA);
                current.setConsecutiveBreachCount(0);
                current.setLastChangeTime(now);
                current.setLastEvaluatedTime(now);
                TriggerStateRepository.updateTriggerState(current);
            });
        }
    }

}
