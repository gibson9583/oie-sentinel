/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.engine;

import java.time.Instant;
import java.util.EnumSet;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mirth.connect.donkey.model.event.ConnectionStatusEventType;
import com.mirth.connect.donkey.model.event.Event;
import com.mirth.connect.donkey.server.event.ConnectionStatusEvent;
import com.mirth.connect.donkey.server.event.EventType;
import com.mirth.connect.server.event.EventListener;
import com.mirth.connect.server.controllers.ControllerFactory;
import com.mirth.connect.donkey.server.channel.Channel;


/**
 * Sentinel's {@code CONNECTION_STATUS} listener feeds the asynchronous
 * writer for {@code sentinel_connector_status_event}.
 *
 * <p>Why a listener instead of reading the engine's dashboardstatus plugin:
 * {@code ConnectionStatusLogController.getConnectionStatesForServer()} throws
 * {@link NullPointerException} as soon as any non-TCP connector reports a
 * state, because its per-connector count maps are only populated for
 * {@code ConnectorCountEvent}s (TCP/MLLP family) while the state map is
 * populated for every connector type — a confirmed engine bug. Registering
 * our own listener on the donkey event bus (exactly what the engine's
 * {@code DashboardConnectorStatusMonitor} does) sidesteps the bug entirely
 * and also removes any dependency on the dashboardstatus extension being
 * installed and enabled.</p>
 *
 * <p>The {@link EventListener} base class starts its consumer thread in its
 * constructor and delivers events on that thread, so this class must only be
 * instantiated when the plugin actually starts, and everything it touches
 * ({@link CollectorState}, the pending map) is thread-safe. It is registered
 * in {@code SentinelServicePlugin.start()} via
 * {@code EventController.addListener} and torn down by
 * {@code removeListener}, which also invokes {@code shutdown()} on the
 * worker thread.</p>
 */
public class SentinelConnectorStatusListener extends EventListener {

    private static final Logger log = LoggerFactory.getLogger(SentinelConnectorStatusListener.class);

    /** Shutdown interrupts the consumer without waiting for its in-flight callback. */
    private volatile boolean retired;
    private long lastLagWarningMillis;

    /**
     * Subscribes to connection-status events only — the event controller
     * routes each listener exclusively to the queues for the types it
     * declares, including per-message TCP status changes.
     */
    @Override
    public Set<EventType> getEventTypes() {
        return EnumSet.of(EventType.CONNECTION_STATUS);
    }

    /**
     * Fence callbacks still reading the old deployment when the engine
     * interrupts this consumer. Already-admitted observations remain available
     * for retry; a late callback must not replace a new listener's intent.
     */
    @Override
    protected void onShutdown() {
        retired = true;
    }

    /**
     * Handles one connection-status event: ignores transient non-state
     * notifications and admits the latest state for asynchronous persistence.
     *
     * <p>The whole body is wrapped in try/catch because this runs on the
     * listener's single consumer thread — an uncaught exception would not
     * kill the thread (the base class swallows {@link Throwable}), but
     * logging here preserves the diagnostic that the base class silently
     * discards.</p>
     */
    @Override
    protected void processEvent(Event event) {
        try {
            if (retired) return;
            if (!(event instanceof ConnectionStatusEvent)) {
                return;
            }
            ConnectionStatusEvent statusEvent = (ConnectionStatusEvent) event;

            long nowMillis = System.currentTimeMillis();
            long eventMillis = statusEvent.getDateTime();
            long lagMillis = nowMillis - eventMillis;
            if (lagMillis >= 10_000 && nowMillis - lastLagWarningMillis >= 60_000) {
                lastLagWarningMillis = nowMillis;
                log.warn("Connector status consumer is {} ms behind", lagMillis);
            }

            ConnectionStatusEventType state = statusEvent.getState();
            // INFO/FAILURE are transient one-off messages, not connection
            // states — recording them would churn the transition history with
            // entries a "connector is DISCONNECTED for N seconds" monitor
            // must never match. They are excluded BY NAME rather than via
            // isState(): the enum declares DISCONNECTED(false) too, so an
            // isState() filter would silently drop the one transition the
            // CONNECTION_STATUS monitor type exists to catch — connectors
            // really do dispatch DISCONNECTED on connection loss, and
            // filtering it out would leave the in-memory state frozen at the
            // last healthy value forever.
            if (state == null
                    || state == ConnectionStatusEventType.INFO
                    || state == ConnectionStatusEventType.FAILURE) {
                return;
            }

            String channelId = statusEvent.getChannelId();
            // Source connectors report metadata id 0; a null (never observed
            // in practice, but the getter is a boxed Integer) is folded into
            // 0 rather than dropped so the event is still attributable.
            int metadataId = statusEvent.getMetaDataId() != null ? statusEvent.getMetaDataId() : 0;

            // Retain the origin timestamp. Relabeling a queued event with its
            // processing time could make a previous deployment look current.
            Instant occurred = Instant.ofEpochMilli(eventMillis);
            Instant now = Instant.ofEpochMilli(nowMillis);
            Channel deployed = ControllerFactory.getFactory().createEngineController().getDeployedChannel(channelId);
            if (deployed == null || deployed.getDeployDate() == null
                    || (deployed.getMetaDataIds() != null && !deployed.getMetaDataIds().contains(metadataId))) {
                return;
            }
            Instant deployedAt = deployed.getDeployDate().toInstant();
            if (occurred.isBefore(deployedAt) || occurred.isAfter(now)) {
                return; // old queued event or an ambiguous reading after clock rollback
            }

            // Admission decides ordering and duplicate suppression atomically
            // with retry publication. A cache snapshot taken here could become
            // stale before the pending check and discard a real transition.
            org.openintegrationengine.plugins.sentinel.shared.model.ConnectorStatusEvent row =
                    new org.openintegrationengine.plugins.sentinel.shared.model.ConnectorStatusEvent();
            row.setChannelId(channelId);
            row.setMetadataId(metadataId);
            row.setNodeId(SentinelLeadership.nodeId());
            row.setNewState(state.name());
            row.setChangedTime(occurred);
            row.setDeploymentTime(deployedAt);
            PendingConnectorObservations.observe(row, () -> !retired);
        } catch (Throwable t) {
            // Never propagate: this thread services every connector's status
            // events; one bad event (or a transient DB outage) must not stop
            // state tracking for the rest of the server.
            log.error("Failed to process connector status event", t);
        }
    }
}
