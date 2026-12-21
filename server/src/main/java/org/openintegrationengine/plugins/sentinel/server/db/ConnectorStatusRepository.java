/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.db;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mirth.connect.server.util.SqlConfig;

import org.openintegrationengine.plugins.sentinel.server.db.NodeLeaseRepository.ConnectorStatusOnset;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.shared.model.ConnectorStatusEvent;

/**
 * Persistence for {@code sentinel_connector_status_event} — the connector
 * connection-state transition history a {@code CONNECTION_STATUS} monitor
 * reads to detect connectors stuck in a failed or unexpected state.
 *
 * <p>Every statement here is a single round trip, so each method calls
 * {@code SqlConfig.getInstance().getSqlSessionManager()} directly rather than
 * opening a manual-commit session. This class holds no state of its own, so
 * like {@code MonitorRepository} and {@code TriggerStateRepository} it is a
 * plain collection of static methods rather than an
 * init()/getInstance()/close() singleton.</p>
 */
public final class ConnectorStatusRepository {

    private static final String NAMESPACE = "Sentinel";
    private static final String UNCONFIRMED_PREFIX = "pending:";
    private static final Logger log = LoggerFactory.getLogger(ConnectorStatusRepository.class);

    private ConnectorStatusRepository() {
    }

    /** Qualifies a mapped-statement id with this plugin's MyBatis namespace. */
    private static String stmt(String id) {
        return NAMESPACE + "." + id;
    }

    /**
     * Records a connector connection-state transition.
     *
     * @param event the event to persist, populated with its new database ID
     * @throws RepositoryException on persistence failure
     */
    public static void insertConnectorStatusEvent(ConnectorStatusEvent event) {
        try {
            Map<String, Object> params = new HashMap<>();
            params.put("channel_id", event.getChannelId());
            params.put("metadata_id", event.getMetadataId());
            params.put("node_id", event.getNodeId());
            params.put("previous_state", event.getPreviousState());
            params.put("new_state", event.getNewState());
            params.put("changed_time", toTimestamp(event.getChangedTime()));
            params.put("deployment_time", toTimestamp(event.getDeploymentTime()));
            params.put("writeConfirmation", event.writeConfirmation());

            SqlConfig.getInstance().getSqlSessionManager().insert(stmt("insertConnectorStatusEvent"), params);
            if (params.get("id") instanceof Number id) event.setId(id.longValue());
        } catch (Exception e) {
            log.error("Failed to insert connector status event for channel {}, metadata {}",
                    event.getChannelId(), event.getMetadataId(), e);
            throw new RepositoryException(e);
        }
    }

    public static void markUnconfirmed(ConnectorStatusEvent event) {
        if (event.writeConfirmation() == null) event.writeConfirmation(UNCONFIRMED_PREFIX + UUID.randomUUID());
    }

    public static boolean isUnconfirmed(String confirmation) {
        return confirmation != null && confirmation.startsWith(UNCONFIRMED_PREFIX);
    }

    /**
     * Attests what was pending after this row committed. The insert's token
     * makes confirmation idempotent, including when a retry follows a lost reply.
     * If a driver omitted the ID, the indexed connector identity scopes the lookup.
     */
    public static void confirmConnectorStatusEvent(ConnectorStatusEvent event, ConnectorStatusOnset replacement) {
        Map<String, Object> params = new HashMap<>();
        params.put("id", event.getId());
        params.put("channelId", event.getChannelId());
        params.put("metadataId", event.getMetadataId());
        params.put("nodeId", event.getNodeId());
        params.put("token", event.writeConfirmation());
        params.put("confirmation", replacement == null ? "null" : Json.write(replacement));
        SqlConfig.getInstance().getSqlSessionManager().update(stmt("confirmConnectorStatusEvent"), params);
    }

    /**
     * Fetches the most recent connector status event for one connector.
     *
     * @param channelId  the OIE channel id (a UUID string)
     * @param metadataId the connector metadata id within the channel
     * @return the most recently inserted event, or {@code null}
     *         if this connector has never recorded one
     * @throws RepositoryException on persistence failure
     */
    public static ConnectorStatusEvent getLatestConnectorStatusEvent(String channelId, int metadataId) {
        try {
            Map<String, Object> params = new HashMap<>();
            params.put("channelId", channelId);
            params.put("metadataId", metadataId);

            Map<String, Object> row = SqlConfig.getInstance().getSqlSessionManager()
                    .selectOne(stmt("getLatestConnectorStatusEvent"), params);

            return row != null ? toConnectorStatusEvent(row) : null;
        } catch (Exception e) {
            log.error("Failed to get latest connector status event for channel {}, metadata {}",
                    channelId, metadataId, e);
            throw new RepositoryException(e);
        }
    }

    /**
     * Fetches the latest known state for every node/connector pair in a
     * channel. The generated row id, not the wall-clock timestamp, defines
     * arrival order so an NTP rollback cannot resurrect an older state.
     *
     * @param channelId the OIE channel id
     * @return one event per observed {@code (metadata_id, node_id)} pair,
     *         ordered by connector and node; never {@code null}
     * @throws RepositoryException on persistence failure
     */
    public static List<ConnectorStatusEvent> listLatestConnectorStatusEvents(String channelId) {
        try {
            Map<String, Object> params = new HashMap<>();
            params.put("channelId", channelId);
            List<Map<String, Object>> rows = SqlConfig.getInstance().getSqlSessionManager()
                    .selectList(stmt("listLatestConnectorStatusEvents"), params);
            List<ConnectorStatusEvent> results = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                results.add(toConnectorStatusEvent(row));
            }
            return results;
        } catch (Exception e) {
            log.error("Failed to list latest connector status events for channel {}", channelId, e);
            throw new RepositoryException(e);
        }
    }

    /**
     * Deletes superseded connector status events older than a cutoff, in
     * chunks (see {@link ChunkedDelete}). The newest row for every
     * connector/node pair is retained regardless of age because it is the
     * durable current state consumed by the cluster evaluator. This table
     * gains a row on every connector
     * state transition — a flapping connector writes tens of thousands a day
     * — so the nightly prune covers it like the other growth tables.
     *
     * @param cutoff rows with {@code changed_time} before this are removed
     * @return the number of rows deleted across all passes
     * @throws RepositoryException on persistence failure
     */
    public static int deleteConnectorStatusEventsOlderThan(Instant cutoff) {
        return ChunkedDelete.run(stmt("deleteConnectorStatusEventsOlderThan"), cutoff, "connector status events");
    }

    public static int deleteConnectorStatusEventsOlderThan(Instant cutoff, LeaseFence fence) {
        return ChunkedDelete.run(
                stmt("deleteConnectorStatusEventsOlderThan"), cutoff, "connector status events", fence);
    }

    /**
     * Lists connector status events for a channel within a time range,
     * ordered by {@code changed_time}.
     *
     * @param channelId the OIE channel id (a UUID string)
     * @param from      start of the range, inclusive
     * @param to        end of the range, inclusive
     * @return matching events ordered by {@code changed_time} ascending;
     *         never {@code null}
     * @throws RepositoryException on persistence failure
     */
    public static List<ConnectorStatusEvent> listConnectorStatusEvents(String channelId, Instant from, Instant to) {
        try {
            Map<String, Object> params = new HashMap<>();
            params.put("channelId", channelId);
            params.put("from", toTimestamp(from));
            params.put("to", toTimestamp(to));

            List<Map<String, Object>> rows = SqlConfig.getInstance().getSqlSessionManager()
                    .selectList(stmt("listConnectorStatusEvents"), params);

            List<ConnectorStatusEvent> results = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                results.add(toConnectorStatusEvent(row));
            }
            return results;
        } catch (Exception e) {
            log.error("Failed to list connector status events for channel {} in range {}..{}", channelId, from, to, e);
            throw new RepositoryException(e);
        }
    }

    // ========== Map <-> DTO conversion ==========

    private static ConnectorStatusEvent toConnectorStatusEvent(Map<String, Object> row) {
        ConnectorStatusEvent event = new ConnectorStatusEvent();

        Object id = row.get("id");
        event.setId(id != null ? ((Number) id).longValue() : null);

        event.setChannelId((String) row.get("channel_id"));

        Object metadataId = row.get("metadata_id");
        event.setMetadataId(metadataId != null ? ((Number) metadataId).intValue() : 0);

        event.setNodeId((String) row.get("node_id"));
        event.setPreviousState((String) row.get("previous_state"));
        event.setNewState((String) row.get("new_state"));
        event.setChangedTime(toInstant(row.get("changed_time")));
        event.setDeploymentTime(toInstant(row.get("deployment_time")));
        event.writeConfirmation((String) row.get("write_confirmation"));
        return event;
    }

    /** Converts an {@link Instant} to the {@link Timestamp} MyBatis/JDBC expects as a bound parameter. */
    private static Timestamp toTimestamp(Instant value) {
        return value != null ? Timestamp.from(value) : null;
    }

    /** Converts the {@link Timestamp} JDBC hands back from a SELECT to an {@link Instant}. */
    private static Instant toInstant(Object value) {
        if (value == null) {
            return null;
        }
        return ((Timestamp) value).toInstant();
    }
}
