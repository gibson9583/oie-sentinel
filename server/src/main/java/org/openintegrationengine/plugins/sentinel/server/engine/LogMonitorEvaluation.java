/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.engine;

import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;

import org.openintegrationengine.plugins.sentinel.server.alert.ActionDispatcher;
import org.openintegrationengine.plugins.sentinel.server.alert.AlertPayload;
import org.openintegrationengine.plugins.sentinel.server.alert.MatchedLines;
import org.openintegrationengine.plugins.sentinel.server.db.AlertEventRepository;
import org.openintegrationengine.plugins.sentinel.server.db.AlertLifecycleTransaction;
import org.openintegrationengine.plugins.sentinel.server.db.LeaseFence;
import org.openintegrationengine.plugins.sentinel.server.db.TriggerStateRepository;
import org.openintegrationengine.plugins.sentinel.server.evaluate.EvaluationOutcome;
import org.openintegrationengine.plugins.sentinel.server.evaluate.LogEventsEvaluator;
import org.openintegrationengine.plugins.sentinel.server.evaluate.LogLateCounts;
import org.openintegrationengine.plugins.sentinel.server.log.LogEventsConfig;
import org.openintegrationengine.plugins.sentinel.server.log.LogNotifications;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertEvent;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertStatus;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.MonitorKind;
import org.openintegrationengine.plugins.sentinel.shared.model.SentinelSettings;
import org.openintegrationengine.plugins.sentinel.shared.model.TriggerState;
import org.openintegrationengine.plugins.sentinel.shared.model.TriggerStatus;

/**
 * The leader's half of a Log monitor: its condition, its outcome and, for
 * problems, its clear mode. Each occurrence as a notification is not here;
 * the node that matched it writes it at flush time.
 *
 * <p>Problems use {@link TriggerEvaluatorJob}'s state machine, which asks
 * {@link #keepsOpen} and {@link #timedOut} before clearing and calls
 * {@link #addTo} while the condition holds. TIMEOUT counts from the last
 * breach, the last evaluation at which the condition was true; that time is
 * kept as {@code lastBreach} in the open problem's details.</p>
 *
 * <p>A notification outcome fires once each time the condition becomes true
 * and re-arms when it reads false. Its trigger state is PROBLEM while fired,
 * with no alert held; a data gap neither re-arms nor fires it.</p>
 *
 * <p>Saving or enabling the monitor re-arms it too, and its consecutive
 * breaches start again: a trigger state last evaluated before the monitor's
 * updated time belongs to the old definition (see {@link #predatesSave}). An
 * open problem is kept and judged by the new definition.</p>
 *
 * <p>A problem still open when the outcome changes to notifications is no
 * longer evaluated, so the next evaluation resolves it with
 * {@link #OUTCOME_CHANGED_MESSAGE} and the trigger starts fresh.</p>
 */
final class LogMonitorEvaluation {

    private static final Logger log = LoggerFactory.getLogger(LogMonitorEvaluation.class);

    static final String OUTCOME_CHANGED_MESSAGE =
            "Monitor outcome changed to notifications; this problem is no longer evaluated";

    private LogMonitorEvaluation() {
    }

    static void evaluate(Monitor monitor, Instant now, LeaseFence fence, Supplier<SentinelSettings> settings) {
        LogEventsConfig config = LogEventsConfig.lenient(monitor.getId(), monitor.getConfigJson());
        if (config != null && config.notifiesEachOccurrence()) {
            resolveLeftoverProblem(monitor, now, fence);
            return;
        }
        SentinelSettings windowSettings = settings.get();
        if (windowSettings == null) {
            TriggerEvaluatorJob.stillOpen(monitor, ProblemSubject.server(), now, fence);
            return;
        }
        // Its value JSON says where the previous window ended.
        TriggerState prior = ProblemSubject.server().loadTriggerState(monitor.getId(), null);
        EvaluationOutcome outcome;
        try {
            outcome = LogEventsEvaluator.evaluate(monitor, now, windowSettings, prior);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            // An open problem still gets its repeats, escalation and timeout.
            // If that fails too, the evaluation's failure is still the one
            // thrown (the tick logs it), carrying the second as suppressed.
            try {
                TriggerEvaluatorJob.stillOpen(monitor, ProblemSubject.server(), now, fence);
            } catch (VirtualMachineError fatal) {
                fatal.addSuppressed(failure);
                throw fatal;
            } catch (Throwable alsoFailed) {
                failure.addSuppressed(alsoFailed);
                log.error("The open problem of monitor {} ({}) got no repeat, escalation or timeout check after its "
                        + "evaluation failed", monitor.getId(), monitor.getName(), alsoFailed);
            }
            throw failure;
        }
        if (predatesSave(monitor, prior) && prior.getOpenAlertEventId() == null) {
            startAfresh(monitor, now, fence);
        }
        if (LogEventsEvaluator.judgedNothing(outcome)) {
            // No window has new counts: no breach or OK is counted and the
            // last breach stays. An open problem, a problem left from before
            // the outcome became notifications included, still gets its
            // repeats, escalation and timeout on every tick.
            TriggerEvaluatorJob.stillOpen(monitor, ProblemSubject.server(), now, fence);
            return;
        }
        if (config != null && config.outcome() == LogEventsConfig.Outcome.NOTIFICATION) {
            AlertLifecycleTransaction.execute(fence, afterCommit -> {
                AlertEvent fired = applyNotification(monitor, outcome, now, afterCommit);
                if (fired != null) {
                    afterCommit.add(() -> ActionDispatcher.onAlertOpened(fired,
                            AlertPayload.of(fired, monitor, LogNotifications.EVENT_TYPE)));
                }
            });
        } else {
            TriggerEvaluatorJob.applyOutcome(monitor, ProblemSubject.server(), null, outcome, now, fence);
        }
    }

    /**
     * Whether a trigger state comes from another save or enable of the
     * monitor than the one being evaluated, so its fired state and breach
     * count belong to the old definition. The value JSON keeps the updated
     * time it judged ({@code savedAt}); comparing that for equality doesn't
     * depend on clocks or on how the database rounds the time. A state from
     * before {@code savedAt} was kept falls back to comparing times.
     */
    static boolean predatesSave(Monitor monitor, TriggerState state) {
        Instant saved = monitor.getUpdatedTime();
        if (state == null || saved == null) {
            return false;
        }
        String judged = valueField(state.getLastValueJson(), "savedAt");
        if (judged != null) {
            return !judged.equals(saved.toString());
        }
        return state.getLastEvaluatedTime() == null || state.getLastEvaluatedTime().isBefore(saved);
    }

    /** A text field of a value JSON, or {@code null} when it is absent or unreadable. */
    static String valueField(String valueJson, String field) {
        if (valueJson == null || valueJson.isBlank()) {
            return null;
        }
        try {
            JsonNode value = Json.mapper().readTree(valueJson);
            return value != null && value.hasNonNull(field) ? value.get(field).asText() : null;
        } catch (Exception unreadable) {
            return null;
        }
    }

    /** Re-arms a fired notification and drops the breach count, unless a problem is open. */
    private static void startAfresh(Monitor monitor, Instant now, LeaseFence fence) {
        AlertLifecycleTransaction.execute(fence, afterCommit -> {
            TriggerState state = ProblemSubject.server().loadTriggerState(monitor.getId(), null);
            if (predatesSave(monitor, state) && state.getOpenAlertEventId() == null
                    && (state.getState() != TriggerStatus.INSUFFICIENT_DATA || state.getConsecutiveBreachCount() > 0)) {
                state.setState(TriggerStatus.INSUFFICIENT_DATA);
                state.setConsecutiveBreachCount(0);
                state.setLastChangeTime(now);
                TriggerStateRepository.updateTriggerState(state);
            }
        });
    }

    /** @return the notification written by this evaluation, or {@code null} */
    private static AlertEvent applyNotification(Monitor monitor, EvaluationOutcome outcome, Instant now,
            List<Runnable> afterCommit) {
        TriggerState state = ProblemSubject.server().loadTriggerState(monitor.getId(), null);
        boolean isNew = state == null;
        if (isNew) {
            state = new TriggerState();
            state.setMonitorId(monitor.getId());
            state.setSubjectType(ProblemSubject.server().type());
            state.setState(TriggerStatus.INSUFFICIENT_DATA);
            state.setLastChangeTime(now);
        } else {
            resolveForOutcomeChange(monitor, state, now, afterCommit);
        }
        AlertEvent fired = null;
        TriggerStatus next = state.getState();
        int breaches = 0;
        switch (outcome.getResult()) {
            case BREACH:
                if (state.getState() == TriggerStatus.PROBLEM) {
                    break;
                }
                breaches = state.getConsecutiveBreachCount() + 1;
                if (breaches >= Math.max(1, monitor.getMinConsecutiveBreaches())) {
                    fired = LogNotifications.notification(monitor, outcome.getMessage(),
                            LogLateCounts.alertDetails(outcome.getValueJson()), now);
                    fired.setSuppressed(NotificationSuppression.isSuppressed(monitor, ProblemSubject.server(), now));
                    AlertEventRepository.insertAlertEvent(fired);
                    next = TriggerStatus.PROBLEM;
                    breaches = 0;
                }
                break;
            case OK:
                next = TriggerStatus.OK;
                break;
            case INSUFFICIENT_DATA:
                if (state.getState() != TriggerStatus.PROBLEM) {
                    next = TriggerStatus.INSUFFICIENT_DATA;
                }
                break;
        }
        if (next != state.getState()) {
            state.setLastChangeTime(now);
        }
        state.setState(next);
        state.setConsecutiveBreachCount(breaches);
        state.setLastEvaluatedTime(now);
        state.setLastValueJson(MatchedLines.strip(outcome.getValueJson()));
        if (isNew) {
            TriggerStateRepository.insertTriggerState(state);
        } else {
            TriggerStateRepository.updateTriggerState(state);
        }
        return fired;
    }

    /**
     * Each occurrence as a notification has no leader evaluation, so the
     * leader only resolves a problem left from the PROBLEM outcome. The state
     * is read outside a transaction first, so a monitor without one opens none.
     */
    private static void resolveLeftoverProblem(Monitor monitor, Instant now, LeaseFence fence) {
        TriggerState seen = ProblemSubject.server().loadTriggerState(monitor.getId(), null);
        if (seen == null || seen.getOpenAlertEventId() == null) {
            return;
        }
        AlertLifecycleTransaction.execute(fence, afterCommit -> {
            TriggerState state = ProblemSubject.server().loadTriggerState(monitor.getId(), null);
            if (state != null && resolveForOutcomeChange(monitor, state, now, afterCommit)) {
                state.setLastEvaluatedTime(now);
                TriggerStateRepository.updateTriggerState(state);
            }
        });
    }

    /**
     * Resolves a problem opened under the PROBLEM outcome the way the kind-change
     * sweep in {@link TriggerEvaluatorJob} does, with the normal resolution edge,
     * and resets the trigger to INSUFFICIENT_DATA with no breaches counted.
     *
     * @return whether the state held a problem; the caller saves the state
     */
    private static boolean resolveForOutcomeChange(Monitor monitor, TriggerState state, Instant now,
            List<Runnable> afterCommit) {
        if (state.getOpenAlertEventId() == null) {
            return false;
        }
        TriggerEvaluatorJob.resolveOpenAlert(monitor, state, OUTCOME_CHANGED_MESSAGE, now, afterCommit);
        state.setState(TriggerStatus.INSUFFICIENT_DATA);
        state.setConsecutiveBreachCount(0);
        state.setLastChangeTime(now);
        return true;
    }

    /** For an OK verdict: whether a Log problem stays open, because a person or the timeout clears it. */
    static boolean keepsOpen(Monitor monitor, TriggerState state, Instant now) {
        LogEventsConfig config = openLogProblem(monitor, state);
        if (config == null) {
            return false;
        }
        return config.clearMode() == LogEventsConfig.ClearMode.MANUAL
                || (config.clearMode() == LogEventsConfig.ClearMode.TIMEOUT && !elapsed(config, state, now));
    }

    /** For an INSUFFICIENT_DATA verdict: whether a TIMEOUT problem's time is up, data or not. */
    static boolean timedOut(Monitor monitor, TriggerState state, Instant now) {
        LogEventsConfig config = openLogProblem(monitor, state);
        return config != null && config.clearMode() == LogEventsConfig.ClearMode.TIMEOUT
                && elapsed(config, state, now);
    }

    /** While the condition holds, the open Log problem takes the latest evaluation. */
    static void addTo(Monitor monitor, TriggerState state, EvaluationOutcome outcome) {
        if (openLogProblem(monitor, state) != null && outcome.getValueJson() != null) {
            AlertEventRepository.updateAlertEventDetails(state.getOpenAlertEventId(), outcome.getMessage(),
                    LogLateCounts.alertDetails(outcome.getValueJson()));
        }
    }

    private static LogEventsConfig openLogProblem(Monitor monitor, TriggerState state) {
        if (state.getOpenAlertEventId() == null || monitor.getMonitorType() == null
                || monitor.getMonitorType().kind() != MonitorKind.LOG) {
            return null;
        }
        return LogEventsConfig.lenient(monitor.getId(), monitor.getConfigJson());
    }

    private static boolean elapsed(LogEventsConfig config, TriggerState state, Instant now) {
        AlertEvent open = AlertEventRepository.getAlertEvent(state.getOpenAlertEventId());
        if (open == null || open.getStatus() != AlertStatus.PROBLEM) {
            return true;
        }
        Instant lastBreach = open.getOpenedTime();
        try {
            lastBreach = Instant.parse(Json.mapper().readTree(open.getDetailsJson()).path("lastBreach").asText());
        } catch (Exception e) {
            // Details from before lastBreach existed, or damaged: count from the opening.
        }
        return lastBreach == null || !now.isBefore(lastBreach.plusSeconds(config.clearAfterSeconds()));
    }
}
