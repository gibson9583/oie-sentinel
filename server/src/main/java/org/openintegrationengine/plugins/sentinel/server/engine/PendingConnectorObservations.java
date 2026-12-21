/* OIE Sentinel — Published under the Mozilla Public License 2.0. */
package org.openintegrationengine.plugins.sentinel.server.engine;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import com.mirth.connect.donkey.model.event.ConnectionStatusEventType;
import com.mirth.connect.donkey.server.channel.Channel;
import com.mirth.connect.server.controllers.ControllerFactory;
import org.openintegrationengine.plugins.sentinel.server.db.ConnectorStatusRepository;
import org.openintegrationengine.plugins.sentinel.server.db.NodeLeaseRepository.ChannelDeployment;
import org.openintegrationengine.plugins.sentinel.server.db.NodeLeaseRepository.ConnectorStatusOnset;
import org.openintegrationengine.plugins.sentinel.server.db.NodeLeaseRepository.PendingConnectorStatus;
import org.openintegrationengine.plugins.sentinel.server.evaluate.EvaluationOutcome.Result;
import org.openintegrationengine.plugins.sentinel.shared.model.ConnectorStatusEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Latest uncommitted state per deployed connector, retried without blocking node heartbeats. */
public final class PendingConnectorObservations {
    private static final Logger log = LoggerFactory.getLogger(PendingConnectorObservations.class);
    private record Identity(String channelId, int metadataId) { }
    /** The row's changedTime is the onset; observedThrough orders later callbacks. */
    record PendingObservation(ConnectorStatusEvent row, Instant observedThrough,
                              long pendingSince, boolean failed) {
        boolean unhealthy(long now) {
            return failed || now - pendingSince >= STALL_NANOS;
        }
    }
    record WriteConfirmation(ConnectorStatusEvent row, ConnectorStatusOnset replacement) { }
    // A normal dispatch interval should not withdraw health for every connector
    // on a busy node. A failed write or a stalled writer must still do so.
    private static final long STALL_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final ConcurrentHashMap<Identity, PendingObservation> pending = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Identity, WriteConfirmation> confirmations = new ConcurrentHashMap<>();
    private static final ReentrantLock writer = new ReentrantLock();
    private static final Map<String, Set<StatusRead>> statusReads = new HashMap<>();
    // Access only while holding statusReads. There is at most one JDBC writer.
    private static ConnectorStatusEvent writing;
    private static final Object retryWorkerLock = new Object();
    private static ExecutorService retryExecutor;
    private static boolean retryInFlight;
    private static boolean retryRequested;
    private PendingConnectorObservations() { }

    /**
     * Admission follows the listener's lifetime, not heartbeat readiness: a
     * newly registered listener must retain events before the first heartbeat.
     * The predicate only reads that listener's retirement flag.
     */
    static void observe(ConnectorStatusEvent row, BooleanSupplier acceptingObservations) {
        Identity key = new Identity(row.getChannelId(), row.getMetadataId());
        // The same per-identity operation also publishes committed state below.
        // No JDBC or engine inventory reads are allowed inside it: new events
        // must still be admitted while the single writer is blocked.
        pending.compute(key, (ignored, prior) -> {
            // Serialize the retirement decision with current admission and
            // publication. Checking only before compute could clobber a newer
            // listener's observation after waiting for this connector's lock.
            if (!acceptingObservations.getAsBoolean()) return prior;
            CollectorState collector = CollectorState.getInstance();
            CollectorState.ConnectorState committed = collector.getConnectorState(key.channelId(), key.metadataId());
            if (committed != null && (!row.getDeploymentTime().equals(committed.deploymentTime)
                    || committed.since == null || committed.since.isBefore(row.getDeploymentTime()))) {
                committed = null;
            }
            boolean sameDeployment = prior != null && prior.row().getDeploymentTime().equals(row.getDeploymentTime());
            if (sameDeployment) {
                if (prior.observedThrough().isAfter(row.getChangedTime())) return prior;
                if (prior.row().getNewState().equals(row.getNewState())) {
                    // Keep the original continuous-state onset, but remember
                    // this newer observation so delayed different states lose.
                    return new PendingObservation(prior.row(), row.getChangedTime(), prior.pendingSince(), prior.failed());
                }
            } else if (committed != null) {
                if (committed.observedThrough != null && committed.observedThrough.isAfter(row.getChangedTime())) {
                    return prior;
                }
                if (committed.state.name().equals(row.getNewState())) {
                    collector.putConnectorState(key.channelId(), key.metadataId(), committed.state,
                            committed.since, committed.deploymentTime, row.getChangedTime());
                    return null; // current steady state, with its ordering watermark advanced
                }
            }
            row.setPreviousState(committed != null ? committed.state.name() : null);
            // Churn must not restart the stall clock or bypass failure backoff.
            return new PendingObservation(row, row.getChangedTime(),
                    sameDeployment ? prior.pendingSince() : System.nanoTime(), sameDeployment && prior.failed());
        });
    }

    /** Retire obsolete identities even when the writer is stuck in JDBC. */
    static void pruneObsolete(long generation) {
        for (var entry : pending.entrySet()) {
            if (!SentinelLeadership.isConnectorObservationGenerationCurrent(generation)) return;
            try {
                Channel current = ControllerFactory.getFactory().createEngineController()
                        .getDeployedChannel(entry.getKey().channelId());
                if (obsolete(current, entry.getValue().row())) {
                    pending.computeIfPresent(entry.getKey(), (ignored, latest) ->
                            SentinelLeadership.isConnectorObservationGenerationCurrent(generation)
                                    && latest == entry.getValue() ? null : latest);
                }
            } catch (Exception uncertainInventory) {
                // Keep an uncertain observation; retry after inventory recovers.
                log.debug("Cannot prune pending connector observation", uncertainInventory);
            }
        }
        for (var entry : confirmations.entrySet()) {
            if (!SentinelLeadership.isConnectorObservationGenerationCurrent(generation)) return;
            try {
                Channel current = ControllerFactory.getFactory().createEngineController()
                        .getDeployedChannel(entry.getKey().channelId());
                if (SentinelLeadership.isConnectorObservationGenerationCurrent(generation)
                        && obsolete(current, entry.getValue().row())) {
                    confirmations.remove(entry.getKey(), entry.getValue());
                }
            } catch (Exception uncertainInventory) {
                log.debug("Cannot prune connector write confirmation", uncertainInventory);
            }
        }
    }

    private static boolean obsolete(Channel channel, ConnectorStatusEvent row) {
        return channel == null || (channel.getDeployDate() != null
                && !channel.getDeployDate().toInstant().equals(row.getDeploymentTime()))
                || (channel.getMetaDataIds() != null && !channel.getMetaDataIds().contains(row.getMetadataId()));
    }

    public static boolean isPending(String channelId, int metadataId) {
        return pending.containsKey(new Identity(channelId, metadataId));
    }

    /** Immutable view of one admission, without exposing the writer's mutable row. */
    public record PendingState(String state, Instant changedTime, Instant deploymentTime, boolean unhealthy) { }

    public static PendingState pendingState(String channelId, int metadataId) {
        PendingObservation observation = pending.get(new Identity(channelId, metadataId));
        if (observation == null) return null;
        return new PendingState(observation.row().getNewState(), observation.row().getChangedTime(),
                observation.row().getDeploymentTime(), observation.unhealthy(System.nanoTime()));
    }

    /** Capture the latest pending and selected writes for the heartbeat's runtime inventory. */
    static Map<String, Map<Integer, PendingConnectorStatus>> snapshotForPresence(Map<String, ChannelDeployment> inventory) {
        Map<String, Map<Integer, PendingConnectorStatus>> summaries = new HashMap<>();
        synchronized (statusReads) {
            for (var entry : pending.entrySet()) {
                ConnectorStatusEvent row = entry.getValue().row();
                if (matchesDeployment(inventory, row)) {
                    summaries.computeIfAbsent(row.getChannelId(), ignored -> new HashMap<>()).put(row.getMetadataId(),
                            new PendingConnectorStatus(onset(row), null));
                }
            }
            ConnectorStatusEvent selected = writing;
            if (selected != null && matchesDeployment(inventory, selected)) {
                var connectors = summaries.computeIfAbsent(selected.getChannelId(), ignored -> new HashMap<>());
                ConnectorStatusOnset selectedOnset = onset(selected);
                connectors.compute(selected.getMetadataId(), (ignored, summary) -> {
                    ConnectorStatusOnset latest = summary == null ? null : summary.pending();
                    return selectedOnset.equals(latest) ? summary : new PendingConnectorStatus(latest, selectedOnset);
                });
            }
        }
        return summaries;
    }

    private static boolean matchesDeployment(Map<String, ChannelDeployment> inventory, ConnectorStatusEvent row) {
        ChannelDeployment deployment = inventory.get(row.getChannelId());
        return deployment != null && deployment.deployedTime().equals(row.getDeploymentTime())
                && deployment.metadataIds().contains(row.getMetadataId());
    }

    private static ConnectorStatusOnset onset(ConnectorStatusEvent row) {
        return new ConnectorStatusOnset(row.getNewState(), row.getChangedTime());
    }

    /**
     * Tracks writes that overlap the SQL read and the pending lookup. An
     * in-flight write can still commit after a newer admission replaces it.
     */
    public static StatusRead beginStatusRead(String channelId, BiFunction<String, Instant, Result> classify) {
        StatusRead read = new StatusRead(channelId, classify);
        synchronized (statusReads) {
            if (writing != null && channelId.equals(writing.getChannelId())) read.includeWrite(writing);
            statusReads.computeIfAbsent(channelId, ignored -> new HashSet<>()).add(read);
        }
        return read;
    }

    private record WriteOverlap(Instant deploymentTime, Result result) { }

    public static final class StatusRead implements AutoCloseable {
        private final String channelId;
        private final BiFunction<String, Instant, Result> classify;
        private final Map<Integer, WriteOverlap> overlaps = new HashMap<>();

        private StatusRead(String channelId, BiFunction<String, Instant, Result> classify) {
            this.channelId = channelId;
            this.classify = classify;
        }

        private void includeWrite(ConnectorStatusEvent row) {
            int metadataId = row.getMetadataId();
            Instant deployment = row.getDeploymentTime();
            WriteOverlap prior = overlaps.get(metadataId);
            Result result = classify.apply(row.getNewState(), row.getChangedTime());
            // Once two writes disagree, no later write can make the entire overlap unanimous.
            if (prior != null && (prior.result() != result || !deployment.equals(prior.deploymentTime()))) {
                result = Result.INSUFFICIENT_DATA;
            }
            overlaps.put(metadataId, new WriteOverlap(deployment, result));
        }

        /** Call after sampling pending state so the same write cannot fall between the two reads. */
        public boolean canUse(ConnectorStatusEvent row, Result durable) {
            synchronized (statusReads) {
                WriteOverlap overlap = overlaps.get(row.getMetadataId());
                return overlap == null || (overlap.result() == durable
                        && overlap.deploymentTime().equals(row.getDeploymentTime()));
            }
        }

        @Override
        public void close() {
            synchronized (statusReads) {
                statusReads.computeIfPresent(channelId, (ignored, reads) -> {
                    reads.remove(this);
                    return reads.isEmpty() ? null : reads;
                });
            }
        }
    }

    private static PendingObservation selectWrite(Identity key, boolean retryFailures) {
        synchronized (statusReads) {
            // Select the latest intent while readers are excluded from validating
            // a snapshot. Inventory lookup can block after selection.
            PendingObservation observation = pending.get(key);
            if (observation == null || (observation.failed() && !retryFailures)) return null;
            writing = observation.row();
            for (StatusRead read : statusReads.getOrDefault(key.channelId(), Set.of())) {
                read.includeWrite(writing);
            }
            return observation;
        }
    }

    private static void endWrite() {
        synchronized (statusReads) {
            writing = null;
        }
    }

    static boolean hasUnhealthyObservations() {
        long now = System.nanoTime();
        for (PendingObservation observation : pending.values()) {
            if (observation.unhealthy(now)) return true;
        }
        return false;
    }

    /** One worker and no queued retries, including while an old lifecycle's JDBC call is stuck. */
    static void requestFlush(long generation, boolean retryFailures) {
        synchronized (retryWorkerLock) {
            if (!SentinelLeadership.isConnectorObservationGenerationCurrent(generation)
                    || (pending.isEmpty() && (confirmations.isEmpty() || !(retryFailures || retryRequested)))) return;
            // A heartbeat can land mid-pass. Carry its retry request to the
            // next available tick without queuing work behind a blocked writer.
            retryRequested |= retryFailures;
            if (retryExecutor != null && retryExecutor.isShutdown() && !retryExecutor.isTerminated()) return;
            if (retryInFlight) return;
            if (retryExecutor == null || retryExecutor.isTerminated()) {
                retryExecutor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                        new SynchronousQueue<>(), runnable -> {
                            Thread thread = new Thread(runnable, "sentinel-observation-retry");
                            thread.setDaemon(true);
                            return thread;
                        });
            }
            boolean includeFailures = retryRequested;
            retryInFlight = true;
            try {
                retryExecutor.execute(() -> {
                    try {
                        flush(generation, includeFailures);
                    } finally {
                        synchronized (retryWorkerLock) { retryInFlight = false; }
                    }
                });
                retryRequested = false;
            } catch (RejectedExecutionException busyOrStopped) {
                // A prior task may be leaving the executor after clearing its flag.
                // The pending map retains the work for a later heartbeat.
                retryInFlight = false;
            }
        }
    }

    static void stopRetryWorker() {
        synchronized (retryWorkerLock) {
            retryRequested = false;
            if (retryExecutor != null) retryExecutor.shutdownNow();
            // Keep the executor until it terminates: interrupt-insensitive JDBC
            // must not accumulate one blocked worker on each plugin restart.
            // Never join here: publication acquires SentinelLeadership's monitor.
        }
    }

    /**
     * Coalescing bounds retention to one latest observation per deployed identity;
     * undeploy/redeploy removes obsolete entries on every heartbeat. Only one
     * writer may persist rows, while new events can replace a blocked write's
     * pending value. Compare-and-remove cannot discard that newer observation.
     */
    static void flush() { flush(SentinelLeadership.connectorObservationGeneration(), true); }

    private static void flush(long generation, boolean retryFailures) {
        if (!SentinelLeadership.isConnectorObservationGenerationCurrent(generation)) return;
        if ((pending.isEmpty() && (!retryFailures || confirmations.isEmpty())) || !writer.tryLock()) return;
        try {
            if (retryFailures) {
                for (var entry : confirmations.entrySet()) {
                    if (!SentinelLeadership.isConnectorObservationGenerationCurrent(generation)) return;
                    confirm(entry.getKey(), entry.getValue());
                }
            }
            for (Identity key : pending.keySet()) {
                if (!SentinelLeadership.isConnectorObservationGenerationCurrent(generation)) return;
                PendingObservation observation = selectWrite(key, retryFailures);
                if (observation == null) continue;
                ConnectorStatusEvent row = observation.row();
                boolean committed = false;
                var published = new AtomicReference<WriteConfirmation>();
                try {
                    Channel channel = ControllerFactory.getFactory().createEngineController()
                            .getDeployedChannel(key.channelId());
                    if (obsolete(channel, row)) {
                        pending.remove(key, observation);
                        continue;
                    }
                    if (channel.getDeployDate() == null || channel.getMetaDataIds() == null) continue;
                    if (row.getId() == null) {
                        ConnectorStatusRepository.markUnconfirmed(row);
                        ConnectorStatusRepository.insertConnectorStatusEvent(row);
                    }
                    committed = true;
                    SentinelLeadership.publishConnectorObservation(generation, () -> {
                        Channel current = ControllerFactory.getFactory().createEngineController()
                                .getDeployedChannel(key.channelId());
                        if (obsolete(current, row)) {
                            pending.remove(key, observation);
                            return;
                        }
                        if (current.getDeployDate() == null || current.getMetaDataIds() == null) return;
                        PendingObservation remaining = pending.compute(key, (ignored, currentPending) -> {
                            // Same-state observations admitted during the write
                            // share its row, so no duplicate INSERT is needed.
                            boolean sameTransition = currentPending != null && currentPending.row() == row;
                            Instant observedThrough = sameTransition ? currentPending.observedThrough() : observation.observedThrough();
                            CollectorState.getInstance().putConnectorState(key.channelId(), key.metadataId(),
                                    ConnectionStatusEventType.valueOf(row.getNewState()), row.getChangedTime(),
                                    row.getDeploymentTime(), observedThrough);
                            CollectorState.getInstance().recordConnectorEvent(Instant.now());
                            if (sameTransition || currentPending == null) return null;
                            if (!currentPending.row().getDeploymentTime().equals(row.getDeploymentTime())) return currentPending;
                            // A different transition arrived during JDBC. The writer
                            // made progress, but the replacement still needs a commit.
                            currentPending.row().setPreviousState(row.getNewState());
                            return new PendingObservation(currentPending.row(), currentPending.observedThrough(), System.nanoTime(), false);
                        });
                        // Confirm the exact transition retained by publication, including
                        // admissions during the post-commit deployment check.
                        published.set(confirmationFor(row, remaining));
                    });
                } catch (Exception failure) {
                    pending.computeIfPresent(key, (ignored, latest) ->
                            latest.row().getDeploymentTime().equals(row.getDeploymentTime())
                                    ? new PendingObservation(latest.row(), latest.observedThrough(), latest.pendingSince(), true)
                                    : latest);
                    log.warn("Connector observation for {}/{} remains pending; heartbeat will retry",
                            key.channelId(), key.metadataId(), failure);
                } finally {
                    endWrite();
                }
                if (committed) {
                    WriteConfirmation confirmation = published.get();
                    if (confirmation == null) {
                        // Stop or an unavailable deployment can skip cache publication
                        // and even retire the pending entry. Still confirm the committed
                        // row using the latest same-deployment intent after that check.
                        confirmation = confirmationFor(row, pending.get(key));
                    }
                    confirmations.put(key, confirmation);
                    if (SentinelLeadership.isConnectorObservationGenerationCurrent(generation)) confirm(key, confirmation);
                }
            }
        } finally {
            writer.unlock();
        }
    }

    private static WriteConfirmation confirmationFor(ConnectorStatusEvent row, PendingObservation latest) {
        ConnectorStatusOnset replacement = latest != null && latest.row() != row
                && row.getDeploymentTime().equals(latest.row().getDeploymentTime())
                ? onset(latest.row()) : null;
        return new WriteConfirmation(row, replacement);
    }

    private static void confirm(Identity key, WriteConfirmation confirmation) {
        try {
            ConnectorStatusRepository.confirmConnectorStatusEvent(confirmation.row(), confirmation.replacement());
            confirmations.remove(key, confirmation);
        } catch (Exception failure) {
            log.warn("Connector write confirmation for {}/{} remains pending; heartbeat will retry",
                    key.channelId(), key.metadataId(), failure);
        }
    }
}
