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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mirth.connect.server.util.SqlConfig;
import org.apache.ibatis.session.SqlSessionManager;

import org.openintegrationengine.plugins.sentinel.shared.model.AlertEvent;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertEventFilter;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertKind;
import org.openintegrationengine.plugins.sentinel.shared.model.AlertStatus;
import org.openintegrationengine.plugins.sentinel.shared.model.MonitorHistoryPoint;
import org.openintegrationengine.plugins.sentinel.shared.model.PagedResult;
import org.openintegrationengine.plugins.sentinel.shared.model.Severity;
import org.openintegrationengine.plugins.sentinel.shared.model.SubjectType;

/**
 * Persistence for {@code sentinel_alert_event} — the "Problems" list backing
 * the raised/resolved/acknowledged lifecycle of every monitor breach.
 *
 * <p>Stateless: every method reaches {@link SqlConfig#getInstance()} directly,
 * so unlike {@code RbacRepository} this class carries no constructor-time
 * setup and needs no singleton lifecycle — plain static methods are
 * sufficient. Every statement here is a single MyBatis call (the paginated
 * {@link #listAlertEvents(AlertEventFilter)} runs two independent read-only
 * selects, not a write sequence that needs a shared transaction), so
 * standalone calls use auto-commit. Evaluator calls instead participate in
 * the thread's managed {@link AlertLifecycleTransaction}.</p>
 */
public final class AlertEventRepository {

    private static final String NAMESPACE = "Sentinel";
    private static final Logger log = LoggerFactory.getLogger(AlertEventRepository.class);

    // Stay within Oracle's 1,000-expression IN limit and SQL Server's
    // per-statement parameter budget. Channel values always remain bound.
    private static final int ACKNOWLEDGER_CHANNEL_BATCH_SIZE = 1000;

    /**
     * The character the free-text search uses to escape LIKE wildcards.
     *
     * <p>Must stay in lock-step with the literal {@code ESCAPE '!'} clause in
     * all five {@code *-sqlmap.xml} files' {@code listAlertEvents} and {@code
     * countAlertEvents} statements — the Java side escapes and the SQL side
     * declares, and they only work as a pair.</p>
     *
     * <p>{@code !} rather than the more conventional backslash on purpose.
     * Backslash is already LIKE's implicit escape character on PostgreSQL and
     * MySQL and is additionally a string-literal escape in MySQL, so writing
     * {@code ESCAPE '\'} means something subtly different on each of the five
     * and has to be doubled in some of them. {@code !} has no special meaning
     * to any of them, in either role.</p>
     */
    private static final char LIKE_ESCAPE_CHAR = '!';

    private AlertEventRepository() {
    }

    /** Qualifies a mapped-statement id with the plugin's MyBatis namespace. */
    private static String stmt(String id) {
        return NAMESPACE + "." + id;
    }

    /**
     * Inserts a new alert event.
     *
     * @param event the event to create; its {@code id} field is ignored (the
     *              database assigns it)
     * @return the same {@code event} instance passed in, with {@code id}
     *         populated from the generated key
     * @throws RepositoryException on persistence failure
     */
    public static AlertEvent insertAlertEvent(AlertEvent event) {
        try {
            Map<String, Object> params = toColumnMap(event);
            // useGeneratedKeys writes the assigned id back into params["id"]
            SqlConfig.getInstance().getSqlSessionManager().insert(stmt("insertAlertEvent"), params);
            event.setId(toLong(params.get("id")));
            return event;
        } catch (Exception e) {
            log.error("Failed to insert alert event for monitor {}, channel {}",
                    event.getMonitorId(), event.getChannelId(), e);
            throw new RepositoryException(e);
        }
    }

    /**
     * Inserts several alert events in one JDBC batch, all or nothing, with no
     * leadership fence (see {@link BatchInsert}). Their ids are not read back.
     *
     * @throws RepositoryException on persistence failure, not logged here
     */
    public static void insertAlertEvents(List<AlertEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        try {
            List<Map<String, Object>> rows = new ArrayList<>(events.size());
            for (AlertEvent event : events) rows.add(toColumnMap(event));
            BatchInsert.run(stmt("insertAlertEventInBatch"), rows, LeaseFence.unmanaged(), "alert event batch");
        } catch (Exception e) {
            throw new RepositoryException(e);
        }
    }

    /** Updates the message and details together while the problem is open. */
    public static boolean updateAlertEventDetails(long id, String message, String detailsJson) {
        try {
            Map<String, Object> params = new HashMap<>();
            params.put("id", id);
            params.put("message", message);
            params.put("details_json", detailsJson);
            return SqlConfig.getInstance().getSqlSessionManager().update(stmt("updateAlertEventDetails"), params) == 1;
        } catch (Exception e) {
            log.error("Failed to update details of alert event {}", id, e);
            throw new RepositoryException(e);
        }
    }

    /** Acknowledge only a still-open, unacknowledged row; never rewrite status. */
    public static boolean acknowledgeAlertEvent(AlertEvent event) {
        return conditionalUpdate("acknowledgeAlertEvent", event);
    }

    /** Resolve only a still-open row, leaving acknowledgement ownership intact. */
    public static boolean resolveAlertEvent(AlertEvent event) {
        event.setResolutionPending(true);
        return conditionalUpdate("resolveAlertEvent", event);
    }

    /** Manual resolution stamps acknowledgement only if nobody has already claimed it. */
    public static boolean resolveAlertEventManually(AlertEvent event) {
        event.setResolutionPending(true);
        return conditionalUpdate("resolveAlertEventManually", event);
    }

    /** Updates the latest dispatch-time policy snapshot. */
    public static void setAlertEventSuppressed(long id, boolean suppressed) {
        setDispatchFlag("setAlertEventSuppressed", id, "suppressed", suppressed);
    }

    /** Completes or retries the durable problem edge. */
    public static void setProblemPending(long id, boolean pending) {
        setDispatchFlag("setProblemPending", id, "problemPending", pending);
    }

    /** Completes or retries the durable resolution edge. */
    public static void setResolutionPending(long id, boolean pending) {
        setDispatchFlag("setResolutionPending", id, "resolutionPending", pending);
    }

    private static void setDispatchFlag(String statement, long id, String flag, boolean value) {
        try {
            SqlConfig.getInstance().getSqlSessionManager().update(
                    stmt(statement), Map.of("id", id, flag, value));
        } catch (Exception e) {
            log.error("Failed {} for alert event {}", statement, id, e);
            throw new RepositoryException(e);
        }
    }

    public static List<AlertEvent> listPendingProblemAlertEvents() {
        return listPending("listPendingProblemAlertEvents", Map.of());
    }

    public static List<AlertEvent> listPendingResolvedAlertEvents() {
        return listPending("listPendingResolvedAlertEvents", Map.of());
    }

    /** The upper ID for one notification retry sweep, without loading the alert bodies. */
    public static long latestPendingNotificationId() {
        try {
            Long id = SqlConfig.getInstance().getSqlSessionManager().selectOne(stmt("latestPendingNotificationId"));
            return id != null ? id : 0;
        } catch (Exception e) {
            log.error("Failed to read the last pending notification id", e);
            throw new RepositoryException(e);
        }
    }

    /** One bounded page of notification opened edges, in ID order. */
    public static List<AlertEvent> listPendingNotificationAlertEvents(long after, long through, int limit) {
        return listPending("listPendingNotificationAlertEvents", Map.of("after", after, "through", through,
                "limit", limit));
    }

    private static List<AlertEvent> listPending(String statement, Map<String, Object> params) {
        try {
            List<Map<String, Object>> rows = SqlConfig.getInstance().getSqlSessionManager()
                    .selectList(stmt(statement), params);
            List<AlertEvent> events = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                events.add(buildAlertEvent(row));
            }
            return events;
        } catch (Exception e) {
            log.error("Failed {}", statement, e);
            throw new RepositoryException(e);
        }
    }

    private static boolean conditionalUpdate(String statement, AlertEvent event) {
        try {
            return SqlConfig.getInstance().getSqlSessionManager()
                    .update(stmt(statement), toUpdateParams(event)) == 1;
        } catch (Exception e) {
            log.error("Failed {} for alert event {}", statement, event.getId(), e);
            throw new RepositoryException(e);
        }
    }

    /**
     * Fetches one alert event by its database id.
     *
     * @param id database id to look up
     * @return the event, or {@code null} if no row exists
     * @throws RepositoryException on persistence failure
     */
    public static AlertEvent getAlertEvent(long id) {
        try {
            Map<String, Object> row = SqlConfig.getInstance().getSqlSessionManager()
                    .selectOne(stmt("getAlertEvent"), id);
            return row != null ? buildAlertEvent(row) : null;
        } catch (Exception e) {
            log.error("Failed to get alert event {}", id, e);
            throw new RepositoryException(e);
        }
    }

    /**
     * Lists alert events matching {@code filter}, sorted and paginated, plus
     * the total row count across every page. Runs the mapped {@code
     * listAlertEvents} and {@code countAlertEvents} statements as two
     * independent reads against the same filter — the count is not
     * transactionally consistent with the list under concurrent writes, but
     * a page-control total does not need to be.
     *
     * <p>{@code filter.getSortColumn()}/{@code filter.getSortDir()} are
     * re-validated here (in addition to the allow-list already enforced by
     * {@link AlertEventFilter#setSortColumn(String)}/{@link
     * AlertEventFilter#setSortDir(String)}) immediately before they enter the
     * parameter map that feeds the mapped statement's raw {@code
     * ${sortColumn} ${sortDir}} substitution — belt-and-suspenders at the one
     * point in this class where an unvalidated string would become a SQL
     * injection hole. The monitor authorization predicate is also generated
     * here, exclusively from validated Integer values; see
     * {@link #monitorIdPredicate(List)}.</p>
     *
     * @param filter the filter, sort, and page selection to apply
     * @return the requested page of events plus the total matching row count
     * @throws RepositoryException on persistence failure
     */
    public static PagedResult<AlertEvent> listAlertEvents(AlertEventFilter filter) {
        try {
            int offset = filter.getPage() * filter.getPageSize();

            Map<String, Object> listParams = toFilterParams(filter);
            listParams.put("sortColumn", AlertEventFilter.validateSortColumn(filter.getSortColumn()));
            listParams.put("sortDir", AlertEventFilter.validateSortDir(filter.getSortDir()));
            listParams.put("offset", offset);
            listParams.put("limit", filter.getPageSize());

            List<Map<String, Object>> rows = SqlConfig.getInstance().getSqlSessionManager()
                    .selectList(stmt("listAlertEvents"), listParams);

            List<AlertEvent> items = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                items.add(buildAlertEvent(row));
            }

            // Use the same authorization snapshot for both queries even if
            // a caller changes its mutable filter while the list is read.
            Map<String, Object> countParams = new HashMap<>(listParams);
            Integer total = SqlConfig.getInstance().getSqlSessionManager()
                    .selectOne(stmt("countAlertEvents"), countParams);

            return new PagedResult<>(items, total != null ? total : 0L, filter.getPage(), filter.getPageSize());
        } catch (Exception e) {
            log.error("Failed to list alert events (page={}, pageSize={})", filter.getPage(), filter.getPageSize(), e);
            throw new RepositoryException(e);
        }
    }

    /**
     * Lists the most recently opened alert events, most recent first. Used
     * by dashboard/summary views that want a fixed-size recent feed without
     * the full filter/pagination machinery of {@link
     * #listAlertEvents(AlertEventFilter)}.
     *
     * @param limit maximum number of events to return
     * @return up to {@code limit} events ordered by {@code opened_time}
     *         descending; never {@code null}
     * @throws RepositoryException on persistence failure
     */
    public static List<AlertEvent> listRecentAlertEvents(int limit) {
        return listRecentAlertEvents(limit, null);
    }

    /**
     * @param kind {@code null} for every kind
     * @see #listRecentAlertEvents(int)
     */
    public static List<AlertEvent> listRecentAlertEvents(int limit, AlertKind kind) {
        try {
            Map<String, Object> params = new HashMap<>();
            params.put("limit", limit);
            params.put("kind", kind != null ? kind.name() : null);

            List<Map<String, Object>> rows = SqlConfig.getInstance().getSqlSessionManager()
                    .selectList(stmt("listRecentAlertEvents"), params);

            List<AlertEvent> events = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                events.add(buildAlertEvent(row));
            }
            return events;
        } catch (Exception e) {
            log.error("Failed to list recent alert events (limit={})", limit, e);
            throw new RepositoryException(e);
        }
    }

    /**
     * Returns distinct authors across a snapshot of the authorized channels.
     * Each batch is a separate statement so splitting an IN list also bounds
     * SQL Server's total parameter count. A failed batch fails the whole read;
     * callers never receive a partial directory or an unrestricted retry.
     */
    public static List<Integer> listAcknowledgingUserIds(List<String> channelIdIn) {
        try {
            if (channelIdIn != null && channelIdIn.isEmpty()) return List.of();
            List<String> channels = channelIdIn == null ? null : new ArrayList<>(channelIdIn);
            SqlSessionManager sessions = SqlConfig.getInstance().getSqlSessionManager();
            if (channels == null) {
                Map<String, Object> params = new HashMap<>();
                params.put("channelIdIn", null);
                return sessions.selectList(stmt("listAcknowledgingUserIds"), params);
            }
            LinkedHashSet<Integer> authors = new LinkedHashSet<>();
            for (int start = 0; start < channels.size();) {
                int end = start + Math.min(ACKNOWLEDGER_CHANNEL_BATCH_SIZE, channels.size() - start);
                Map<String, Object> params = new HashMap<>();
                params.put("channelIdIn", new ArrayList<>(channels.subList(start, end)));
                authors.addAll(sessions.<Integer>selectList(stmt("listAcknowledgingUserIds"), params));
                start = end;
            }
            return new ArrayList<>(authors);
        } catch (Exception e) {
            log.error("Failed to list acknowledging users", e);
            throw new RepositoryException(e);
        }
    }

    /**
     * Aggregates one monitor's alert history into per-day points: how many
     * alerts it opened each day, and their mean time to resolve.
     *
     * <p>The aggregation happens in SQL, not in Java. A monitor that has been
     * running for a while accumulates far more events than a chart has pixels —
     * the resolved-alert retention default alone keeps 180 days — and pulling
     * them all back to count them in a loop would make the cost of the chart
     * scale with history rather than with the range asked for.</p>
     *
     * <p>The day bucketing is the one part of this that is genuinely different
     * on every vendor, which is why it lives in the five mapper files rather
     * than here: PostgreSQL has {@code date_trunc('day', ...)}, Oracle
     * {@code TRUNC(...)}, SQL Server {@code CONVERT(date, ...)}, and MySQL and
     * Derby {@code DATE(...)}. The elapsed-seconds arithmetic diverges the same
     * way — {@code EXTRACT(EPOCH FROM ...)}, a {@code DATE} subtraction scaled
     * by 86400, {@code DATEDIFF}, {@code TIMESTAMPDIFF}, and the JDBC escape
     * {@code TIMESTAMPDIFF} respectively — and the integer-division trap in
     * {@code AVG} over an integer expression has to be defused per vendor too.
     * All five agree only on the three column labels this method reads back.</p>
     *
     * <p>Days with no alerts produce no row; see {@link MonitorHistoryPoint}
     * for why, and for what a caller wanting a continuous series must do about
     * it.</p>
     *
     * @param monitorId the monitor whose history to summarize
     * @param from      inclusive lower bound on {@code opened_time}
     * @param to        inclusive upper bound on {@code opened_time}
     * @return one point per day that had at least one alert, oldest first;
     *         never {@code null}
     * @throws RepositoryException on persistence failure
     */
    public static List<MonitorHistoryPoint> listMonitorHistory(int monitorId, Instant from, Instant to) {
        try {
            Map<String, Object> params = new HashMap<>();
            params.put("monitorId", monitorId);
            params.put("from", toTimestamp(from));
            params.put("to", toTimestamp(to));
            params.put("kind", AlertKind.PROBLEM.name());

            List<Map<String, Object>> rows = SqlConfig.getInstance().getSqlSessionManager()
                    .selectList(stmt("listMonitorHistory"), params);

            List<MonitorHistoryPoint> points = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                points.add(buildMonitorHistoryPoint(row));
            }
            return points;
        } catch (Exception e) {
            log.error("Failed to list monitor history (monitorId={}, from={}, to={})", monitorId, from, to, e);
            throw new RepositoryException(e);
        }
    }

    /**
     * Deletes resolved alert events older than a cutoff. Used by the
     * retention job to keep the event table bounded; open ({@code PROBLEM})
     * events are never touched regardless of age.
     *
     * <p>Chunked via {@link ChunkedDelete}. Each removed event also cascades
     * to its {@code sentinel_action_dispatch_log} rows, so the real write
     * amplification per pass is higher than the row count suggests — one more
     * reason not to do this in a single transaction. A storm that opened tens
     * of thousands of alerts is exactly the history that ages out together.</p>
     *
     * @param cutoff resolved events with {@code resolved_time} before this
     *               instant are removed
     * @return the number of rows deleted across all passes
     * @throws RepositoryException on persistence failure
     */
    public static int deleteResolvedAlertEventsOlderThan(Instant cutoff) {
        return ChunkedDelete.run(stmt("deleteResolvedAlertEventsOlderThan"), cutoff, "resolved alert events");
    }

    public static int deleteResolvedAlertEventsOlderThan(Instant cutoff, LeaseFence fence) {
        return ChunkedDelete.run(
                stmt("deleteResolvedAlertEventsOlderThan"), cutoff, "resolved alert events", fence);
    }

    // ========== Map <-> DTO Conversion ==========

    /**
     * Builds the column map for {@code insertAlertEvent} (every {@code
     * sentinel_alert_event} column except {@code id}), keyed by column name
     * to match the mapped statement's {@code #{column_name}} bind variables.
     */
    private static Map<String, Object> toColumnMap(AlertEvent event) {
        Map<String, Object> params = new HashMap<>();
        params.put("monitor_id", event.getMonitorId());
        params.put("subject_type", SubjectType.orChannel(event.getSubjectType()).name());
        params.put("event_kind", AlertKind.orProblem(event.getKind()).name());
        params.put("channel_id", event.getChannelId());
        params.put("metadata_id", event.getMetadataId());
        params.put("severity", event.getSeverity() != null ? event.getSeverity().name() : null);
        params.put("status", event.getStatus() != null ? event.getStatus().name() : null);
        params.put("message", event.getMessage());
        params.put("opened_time", toTimestamp(event.getOpenedTime()));
        params.put("resolved_time", toTimestamp(event.getResolvedTime()));
        params.put("acknowledged_by", event.getAcknowledgedBy());
        params.put("acknowledged_time", toTimestamp(event.getAcknowledgedTime()));
        params.put("ack_comment", event.getAckComment());
        params.put("details_json", event.getDetailsJson());
        params.put("suppressed", event.isSuppressed());
        params.put("problem_pending", event.isProblemPending());
        params.put("resolution_pending", event.isResolutionPending());
        return params;
    }

    /**
     * Builds the parameter map for conditional lifecycle updates: {@code id} plus
     * the handful of columns that statement is allowed to touch. Fields left
     * {@code null} on {@code event} still enter the map (with a null value)
     * so the mapped statement's {@code <if test="... != null">} guards can
     * decide, per column, whether to leave the existing value in place.
     */
    private static Map<String, Object> toUpdateParams(AlertEvent event) {
        Map<String, Object> params = new HashMap<>();
        params.put("id", event.getId());
        params.put("resolution_pending", event.isResolutionPending());
        params.put("status", event.getStatus() != null ? event.getStatus().name() : null);
        params.put("resolved_time", toTimestamp(event.getResolvedTime()));
        params.put("acknowledged_by", event.getAcknowledgedBy());
        params.put("acknowledged_time", toTimestamp(event.getAcknowledgedTime()));
        params.put("ack_comment", event.getAckComment());
        params.put("details_json", event.getDetailsJson());
        return params;
    }

    /**
     * Builds the shared {@code WHERE}-clause parameter map used by both
     * {@code listAlertEvents} and {@code countAlertEvents} — the two mapped
     * statements duplicate the same filter block, so both need an identical
     * parameter map (minus the list-only sort/page keys {@link
     * #listAlertEvents(AlertEventFilter)} adds on top of this).
     */
    private static Map<String, Object> toFilterParams(AlertEventFilter filter) {
        Map<String, Object> params = new HashMap<>();
        params.put("status", filter.getStatus() != null ? filter.getStatus().name() : null);
        params.put("kind", filter.getKind() != null ? filter.getKind().name() : null);

        List<Severity> severityIn = filter.getSeverityIn();
        if (severityIn != null) {
            List<String> severityNames = new ArrayList<>();
            for (Severity severity : severityIn) {
                severityNames.add(severity.name());
            }
            params.put("severityIn", severityNames);
        } else {
            params.put("severityIn", null);
        }

        params.put("channelIdIn", filter.getChannelIdIn() != null
                ? new ArrayList<>(filter.getChannelIdIn()) : null);
        params.put("monitorId", filter.getMonitorId());
        params.put("monitorIdPredicate", monitorIdPredicate(filter.getMonitorIdIn()));
        params.put("monitorType", filter.getMonitorType() != null ? filter.getMonitorType().name() : null);
        params.put("acknowledged", filter.getAcknowledged());
        params.put("from", toTimestamp(filter.getFrom()));
        params.put("to", toTimestamp(filter.getTo()));
        params.put("q", escapeLikeWildcards(filter.getQ()));
        return params;
    }

    /**
     * Builds a literal integer allow-list, with at most 1,000 values in each
     * IN clause (Oracle 19c's limit). Binding one parameter per monitor would
     * exhaust SQL Server's 2,100-parameter budget; splitting those bindings
     * across OR clauses would still exceed the per-statement limit.
     *
     * Only runtime-checked Integer values are rendered, never request text.
     * Reject nulls and raw-list type violations before any SQL is executed.
     * Grouping the entire predicate keeps other filters outside the OR, and
     * leaving pagination/counting in SQL preserves global ordering and totals.
     */
    private static String monitorIdPredicate(List<Integer> monitorIds) {
        if (monitorIds == null) return null;
        if (monitorIds.isEmpty()) return "1 = 0";
        StringBuilder predicate = new StringBuilder("(monitor_id IN (");
        int index = 0;
        for (Object value : monitorIds) {
            if (!(value instanceof Integer id)) {
                throw new IllegalArgumentException("Monitor authorization IDs must be non-null integers");
            }
            if (index > 0) {
                predicate.append(index % 1000 == 0 ? ") OR monitor_id IN (" : ",");
            }
            predicate.append(id.intValue());
            index++;
        }
        return predicate.append("))").toString();
    }

    /**
     * Neutralizes the LIKE metacharacters in a free-text search term so it
     * matches literally.
     *
     * <p>{@code q} is bound as a parameter and was never a SQL injection risk,
     * but binding is not the same as escaping: the value still lands inside a
     * LIKE pattern, where {@code %} and {@code _} keep their wildcard meaning.
     * Searching for {@code 50%} therefore matched every message containing
     * {@code 50}, and a search for {@code a_b} matched {@code axb} — quietly
     * wrong answers rather than errors, which is why it went unnoticed. Each
     * metacharacter is prefixed with {@link #LIKE_ESCAPE_CHAR}, as is the
     * escape character itself so that a literal {@code !} in the search term
     * survives.</p>
     *
     * <p>Escaping is done here rather than in {@link AlertEventFilter} so that
     * the filter keeps holding exactly what the user typed: it is echoed back
     * to the UI and reused to build subsequent requests, and a stored value
     * carrying escape characters would accumulate them on every round trip.
     * This is the last point before the value reaches SQL, and both statements
     * that consume it are fed from this one map.</p>
     *
     * <p>One known gap, deliberately left: SQL Server also treats {@code [} as
     * a wildcard, opening a character class. It is not escaped because Derby
     * and Oracle reject an escape character followed by anything other than
     * {@code %}, {@code _}, or itself, so escaping it would turn a
     * wrong-results bug on one vendor into a hard error on two. A search term
     * containing {@code [} may over-match on SQL Server.</p>
     *
     * @param q the raw search term, or {@code null}
     * @return the term with LIKE metacharacters escaped, or {@code null} if
     *         {@code q} was null (which the mapped statements read as "no
     *         free-text filter")
     */
    private static String escapeLikeWildcards(String q) {
        if (q == null || q.isEmpty()) {
            return q;
        }
        StringBuilder escaped = new StringBuilder(q.length() + 8);
        for (int i = 0; i < q.length(); i++) {
            char c = q.charAt(i);
            if (c == LIKE_ESCAPE_CHAR || c == '%' || c == '_') {
                escaped.append(LIKE_ESCAPE_CHAR);
            }
            escaped.append(c);
        }
        return escaped.toString();
    }

    private static AlertEvent buildAlertEvent(Map<String, Object> row) {
        AlertEvent event = new AlertEvent();
        event.setId(toLong(row.get("id")));

        Integer monitorId = toInteger(row.get("monitor_id"));
        event.setMonitorId(monitorId != null ? monitorId : 0);

        event.setSubjectType(SubjectType.fromStored(row.get("subject_type")));
        event.setKind(AlertKind.fromStored(row.get("event_kind")));
        event.setChannelId((String) row.get("channel_id"));
        event.setMetadataId(toInteger(row.get("metadata_id")));

        Object severity = row.get("severity");
        event.setSeverity(severity != null ? Severity.valueOf(severity.toString()) : null);

        Object status = row.get("status");
        event.setStatus(status != null ? AlertStatus.valueOf(status.toString()) : null);

        event.setMessage((String) row.get("message"));
        event.setOpenedTime(toInstant(row.get("opened_time")));
        event.setResolvedTime(toInstant(row.get("resolved_time")));
        event.setAcknowledgedBy(toInteger(row.get("acknowledged_by")));
        event.setAcknowledgedTime(toInstant(row.get("acknowledged_time")));
        event.setAckComment((String) row.get("ack_comment"));
        event.setDetailsJson((String) row.get("details_json"));
        event.setSuppressed(toBoolean(row.get("suppressed")));
        event.setProblemPending(toBoolean(row.get("problem_pending")));
        event.setResolutionPending(toBoolean(row.get("resolution_pending")));

        return event;
    }

    private static MonitorHistoryPoint buildMonitorHistoryPoint(Map<String, Object> row) {
        MonitorHistoryPoint point = new MonitorHistoryPoint();
        point.setBucket(toBucketInstant(row.get("bucket")));

        Long alertCount = toLong(row.get("alert_count"));
        point.setAlertCount(alertCount != null ? alertCount : 0L);

        point.setAvgResolveSeconds(toDouble(row.get("avg_resolve_seconds")));
        return point;
    }

    /**
     * Converts the day bucket a vendor's date-truncation function produced to
     * the {@link Instant} at the start of that day.
     *
     * <p>The five vendors hand this column back as three different Java types.
     * The ones whose truncation yields a true {@code DATE} (Derby, MySQL, SQL
     * Server) give a {@link java.sql.Date}; PostgreSQL's {@code date_trunc}
     * yields a timestamp and Oracle's {@code TRUNC} an Oracle {@code DATE},
     * both of which arrive as {@link Timestamp}. {@code java.time} values are
     * accepted too, since a driver upgrade can start returning them. Anything
     * else is a mapper/driver mismatch worth failing loudly on rather than
     * silently charting as {@code null}.</p>
     *
     * @param value the raw bucket value from a result row
     * @return the instant starting that day in the JVM's default zone, or
     *         {@code null} if the value is null
     */
    private static Instant toBucketInstant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof java.sql.Date date) {
            return date.toLocalDate().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant();
        }
        if (value instanceof java.time.LocalDate localDate) {
            return localDate.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant();
        }
        if (value instanceof java.time.LocalDateTime localDateTime) {
            return localDateTime.atZone(java.time.ZoneId.systemDefault()).toInstant();
        }
        throw new IllegalStateException("Unexpected history bucket type " + value.getClass().getName()
                + "; the listMonitorHistory mapper for this database returned a column shape this class cannot read");
    }

    /**
     * Coerces an aggregate average to a {@link Double}. {@code AVG} comes back
     * as a {@code Double} from Derby/PostgreSQL/SQL Server but as a {@link
     * java.math.BigDecimal} from MySQL and Oracle, so a direct {@code (Double)}
     * cast throws {@link ClassCastException} on two of the five.
     *
     * @param value the raw value from a result row
     * @return the value as a {@code Double}, or {@code null} if it is null —
     *         which for an average over an all-null input is the normal result,
     *         not an error
     */
    private static Double toDouble(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Double d) {
            return d;
        }
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        return Double.valueOf(value.toString().trim());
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

    /**
     * Coerces a MyBatis-returned key or id to a {@link Long}. Most drivers
     * return a {@code Long} for a {@code BIGINT}/{@code BIGSERIAL} column,
     * but Derby hands back identity/generated keys as a {@link
     * java.math.BigDecimal}, so a direct {@code (Long)} cast throws {@link
     * ClassCastException}. Handles any {@link Number}.
     *
     * @param value the raw value from a params map or result row
     * @return the value as a {@code Long}, or {@code null} if it is null
     */
    private static Long toLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Long l) {
            return l;
        }
        if (value instanceof Number n) {
            return n.longValue();
        }
        return Long.valueOf(value.toString().trim());
    }

    /**
     * Coerces a MyBatis-returned key or id to an {@link Integer}. Most drivers
     * return an {@code Integer}, but Derby hands back identity/generated keys as
     * a {@link java.math.BigDecimal}, so a direct {@code (Integer)} cast throws
     * {@link ClassCastException}. Handles any {@link Number}.
     *
     * @param value the raw value from a params map or result row
     * @return the value as an {@code Integer}, or {@code null} if it is null
     */
    private static Integer toInteger(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Integer i) {
            return i;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        return Integer.valueOf(value.toString().trim());
    }

    /**
     * Coerce a boolean-ish DB value to a Java boolean. Different JDBC drivers
     * return different types for boolean columns (Boolean for Postgres/Derby/MySQL,
     * Number for Oracle/SQL Server).
     */
    private static boolean toBoolean(Object value) {
        if (value == null) return false;
        if (value instanceof Boolean b) return b;
        if (value instanceof Number n) return n.intValue() != 0;
        return false;
    }
}
