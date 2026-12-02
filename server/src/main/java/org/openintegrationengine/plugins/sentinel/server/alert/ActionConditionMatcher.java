/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.alert;

import java.util.Objects;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.openintegrationengine.plugins.sentinel.server.engine.ScopeResolver;
import org.openintegrationengine.plugins.sentinel.shared.model.Action;
import org.openintegrationengine.plugins.sentinel.shared.model.Severity;

/**
 * Decides whether an action's stored condition filter matches a given alert
 * payload — the routing layer that lets one Sentinel installation send
 * DISASTER pages to on-call while WARNING mail goes to a team inbox.
 *
 * <p>The condition language is deliberately tiny: {@code conditionJson} is a
 * JSON array of {@code {field, operator, value}} rows, ANDed together; a
 * {@code null}/blank/empty condition matches everything (an unconditional
 * action is the common case and must need zero configuration). Supported
 * fields/operators:</p>
 *
 * <ul>
 *   <li>{@code SEVERITY} — {@code =}, {@code !=}, {@code >=} (by enum
 *       ordinal, whose order is load-bearing: INFORMATION &lt; WARNING &lt;
 *       AVERAGE &lt; HIGH &lt; DISASTER), {@code IN}</li>
 *   <li>{@code MONITOR_TYPE} — {@code =}, {@code !=}, {@code IN}</li>
 *   <li>{@code MONITOR} — {@code =}, {@code !=}, {@code IN} (monitor
 *       database id — "this action belongs to these monitors"; the UI's
 *       monitor condition is a multi-select that writes an {@code IN}
 *       row)</li>
 *   <li>{@code CHANNEL} — {@code =}, {@code !=}, {@code IN} (channel id,
 *       exact match)</li>
 *   <li>{@code CHANNEL_GROUP} — {@code =}, {@code !=}, {@code IN}
 *       (membership resolved live via
 *       {@link ScopeResolver#strictGroupChannelIds(String)}, so group edits apply
 *       to the next dispatch without touching the action)</li>
 *   <li>{@code CHANNEL_TAG} — {@code =}, {@code !=}, {@code IN} (membership
 *       resolved live via {@link ScopeResolver#strictTagChannelIds(String)}, same
 *       live-resolution contract as CHANNEL_GROUP)</li>
 *   <li>{@code EVENT_TYPE} — {@code =} only ({@code PROBLEM} or
 *       {@code RESOLVED}, or {@code NOTIFICATION} for a Log monitor's
 *       notifications; lifecycle gating normally belongs to
 *       {@code operationMode}, this exists for BOTH-mode actions that still
 *       want one condition row to differ)</li>
 * </ul>
 *
 * <p>A server problem (a LOG_EVENTS alert) belongs to no channel, so
 * {@code CHANNEL}, {@code CHANNEL_GROUP} and {@code CHANNEL_TAG} rows never
 * match it, whatever the operator. That includes {@code !=}: "not channel X"
 * is a statement about a channel, and an action filtered to channels must
 * not start receiving server alerts because the server is not channel X.</p>
 *
 * <p>A server alert also needs the action to name it (see {@link #namesLog}):
 * a {@code MONITOR_TYPE} row with {@code =} or {@code IN} naming its type, or
 * a {@code MONITOR} row with {@code =} or {@code IN} naming its monitor. So an
 * action with no conditions, or only Severity, Event type or {@code !=} rows,
 * never gets one; actions from before Log monitors existed keep receiving
 * exactly what they did.</p>
 *
 * <p>{@code value} is a string, or an array of strings for {@code IN}. Rows
 * are read by {@link ActionConditions}, which every other reader of a
 * condition uses too. Error policy is fail-closed per row: an unknown field, unknown operator,
 * unparseable value, or malformed condition JSON logs a warning and does NOT
 * match. A condition the operator wrote but Sentinel cannot understand must
 * not silently become "always fire" — mis-routing a DISASTER page to a quiet
 * mailbox is worse than a skipped notification plus a warning in the log.</p>
 *
 * <p>Stateless static utility (private constructor) per the plugin's house
 * style.</p>
 */
public final class ActionConditionMatcher {

    private static final Logger log = LoggerFactory.getLogger(ActionConditionMatcher.class);

    private ActionConditionMatcher() {
    }

    /**
     * Evaluates the action's condition rows against the payload.
     *
     * @param action  the action whose {@code conditionJson} to evaluate
     * @param payload the display-resolved alert snapshot being dispatched
     * @return {@code true} if every condition row matches (or there are no
     *         rows); {@code false} on any non-matching or non-understood row
     */
    // Scope lookup uncertainty deliberately propagates: callers defer delivery
    // rather than negating an unknown membership into an allowed exclusion.
    public static boolean matches(Action action, AlertPayload payload) {
        ActionConditions conditions = ActionConditions.of(action);
        return isServer(payload)
                ? namesLog(conditions, monitorTypeOf(payload), payload.getMonitorId()) && rowsMatch(conditions, payload, action)
                : rowsMatch(conditions, payload, action);
    }

    /**
     * Whether the action names this server alert: a {@code MONITOR_TYPE} row
     * with {@code =} or {@code IN} naming its monitor type, or a
     * {@code MONITOR} row with {@code =} or {@code IN} naming its monitor, and
     * no channel, channel group or channel tag row, whatever that row's
     * operator. Escalation targets need it too: they skip their own
     * conditions, but a server alert reaches only an action that names it.
     */
    public static boolean namesLog(Action action, AlertPayload payload) {
        return namesLog(ActionConditions.of(action), monitorTypeOf(payload), payload.getMonitorId());
    }

    /**
     * The rule itself, for a server alert from a monitor of this type and id;
     * {@link ServerAlertReach} asks it of every Log monitor an action could
     * name, so the save-time check is this rule and nothing else.
     */
    static boolean namesLog(ActionConditions conditions, String monitorType, Integer monitorId) {
        if (conditions.shape() != ActionConditions.Shape.ROWS || conditions.hasChannelRow()) {
            return false;
        }
        String id = monitorId == null ? null : String.valueOf(monitorId);
        for (ActionConditions.Row row : conditions.rows()) {
            String actual = row.field() == ActionConditions.Field.MONITOR_TYPE ? monitorType
                    : row.field() == ActionConditions.Field.MONITOR ? id : null;
            for (String candidate : row.named()) {
                if (ActionConditions.same(candidate, actual)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String monitorTypeOf(AlertPayload payload) {
        return payload.getMonitorType() != null ? payload.getMonitorType().name() : null;
    }

    private static boolean rowsMatch(ActionConditions conditions, AlertPayload payload, Action action) {
        switch (conditions.shape()) {
            case NONE:
                return true;
            case UNREADABLE:
                log.warn("Condition JSON of {} does not parse; treating as non-matching (fail closed)", label(action));
                return false;
            case NOT_ARRAY:
                log.warn("Condition JSON of {} is not an array; treating as non-matching (fail closed)",
                        label(action));
                return false;
            default:
                break;
        }
        for (ActionConditions.Row row : conditions.rows()) {
            if (!rowMatches(row, payload, action)) {
                return false;
            }
        }
        // Zero rows (empty array) falls through to here: match-all.
        return true;
    }

    /** Evaluates one {@code {field, operator, value}} row (see class Javadoc for the policy). */
    private static boolean rowMatches(ActionConditions.Row row, AlertPayload payload, Action action) {
        if (!row.isObject()) {
            log.warn("Condition row of {} is not an object; failing the condition", label(action));
            return false;
        }
        if (row.field() == ActionConditions.Field.MISSING || row.operator() == ActionConditions.Operator.MISSING) {
            log.warn("Condition row of {} is missing field/operator; failing the condition", label(action));
            return false;
        }

        switch (row.field()) {
            case SEVERITY:
                return severityMatches(row, payload, action);
            case MONITOR_TYPE:
                return nameMatches(row, monitorTypeOf(payload), action);
            case MONITOR:
                // Monitor ids are integers, but the row's value arrives as
                // JSON strings/numbers; text equality is exact for digit strings.
                return nameMatches(row, String.valueOf(payload.getMonitorId()), action);
            case CHANNEL:
                return !isServer(payload) && channelMatches(row, payload.getChannelId(), action);
            case CHANNEL_GROUP:
                return !isServer(payload) && groupMatches(row, payload.getChannelId(), action);
            case CHANNEL_TAG:
                return !isServer(payload) && tagMatches(row, payload.getChannelId(), action);
            case EVENT_TYPE:
                if (row.operator() == ActionConditions.Operator.EQ) {
                    String expected = single(row, action);
                    return expected != null && ActionConditions.same(expected, payload.getEventType());
                }
                log.warn("Condition row of {}: EVENT_TYPE only supports '='; got '{}'", label(action),
                        row.operatorText());
                return false;
            default:
                log.warn("Condition row of {} has unknown field '{}'; failing the condition",
                        label(action), row.fieldText());
                return false;
        }
    }

    /** Whether the payload is about the server rather than a channel (see class Javadoc). */
    private static boolean isServer(AlertPayload payload) {
        return payload.subject() != null && payload.subject().isServer();
    }

    /**
     * SEVERITY comparison. {@code >=} works on enum ordinals because the
     * {@link Severity} declaration order is the severity order — the usual
     * "notify me for HIGH and worse" rule in one row.
     */
    private static boolean severityMatches(ActionConditions.Row row, AlertPayload payload, Action action) {
        Severity actual = payload.getSeverity();
        if (actual == null) {
            // A payload without a severity cannot satisfy a severity
            // condition; fail closed rather than guess.
            return false;
        }
        if (row.operator() == ActionConditions.Operator.GE) {
            Severity threshold = parseSeverity(single(row, action), action);
            return threshold != null && actual.ordinal() >= threshold.ordinal();
        }
        return nameMatches(row, actual.name(), action);
    }

    /**
     * Generic {@code =}/{@code !=}/{@code IN} over an enum-name-like actual
     * value; comparison ignores ASCII case because condition JSON is
     * hand-written and {@code "high"} obviously means {@code HIGH}.
     */
    private static boolean nameMatches(ActionConditions.Row row, String actual, Action action) {
        switch (row.operator()) {
            case EQ: {
                String expected = single(row, action);
                return expected != null && ActionConditions.same(expected, actual);
            }
            case NE: {
                String expected = single(row, action);
                return expected != null && !ActionConditions.same(expected, actual);
            }
            case IN:
                for (String candidate : row.values()) {
                    if (ActionConditions.same(candidate, actual)) {
                        return true;
                    }
                }
                return false;
            default:
                log.warn("Condition row of {}: {} does not support operator '{}'", label(action), row.field(),
                        row.operatorText());
                return false;
        }
    }

    /**
     * CHANNEL comparison — exact (case-sensitive) id equality, because
     * channel ids are opaque UUIDs, not human-typed names.
     */
    private static boolean channelMatches(ActionConditions.Row row, String channelId, Action action) {
        switch (row.operator()) {
            case EQ: {
                String expected = single(row, action);
                return expected != null && expected.equals(channelId);
            }
            case NE: {
                String expected = single(row, action);
                return expected != null && !Objects.equals(expected, channelId);
            }
            case IN:
                return channelId != null && row.values().contains(channelId);
            default:
                log.warn("Condition row of {}: CHANNEL does not support operator '{}'", label(action),
                        row.operatorText());
                return false;
        }
    }

    /**
     * CHANNEL_GROUP comparison — the value names groups, and membership of
     * the payload's channel is resolved against the live group definition on
     * every evaluation (see class Javadoc for why live resolution is a
     * feature, not a cost worth caching away at this volume).
     */
    private static boolean groupMatches(ActionConditions.Row row, String channelId, Action action) {
        if (channelId == null) {
            return false;
        }
        switch (row.operator()) {
            case EQ: {
                String groupId = single(row, action);
                return groupId != null && isMember(groupId, channelId);
            }
            case NE: {
                String groupId = single(row, action);
                return groupId != null && !isMember(groupId, channelId);
            }
            case IN:
                for (String groupId : row.values()) {
                    if (isMember(groupId, channelId)) {
                        return true;
                    }
                }
                return false;
            default:
                log.warn("Condition row of {}: CHANNEL_GROUP does not support operator '{}'", label(action),
                        row.operatorText());
                return false;
        }
    }

    /** True iff the channel is currently a member of the group (unknown group = empty set = no). */
    private static boolean isMember(String groupId, String channelId) {
        Set<String> members = ScopeResolver.strictGroupChannelIds(groupId);
        return members.contains(channelId);
    }

    /**
     * CHANNEL_TAG comparison — the value names channel tags; membership of
     * the payload's channel is resolved against the live tag definition on
     * every evaluation, exactly like CHANNEL_GROUP.
     */
    private static boolean tagMatches(ActionConditions.Row row, String channelId, Action action) {
        if (channelId == null) {
            return false;
        }
        switch (row.operator()) {
            case EQ: {
                String tagId = single(row, action);
                return tagId != null && isTagged(tagId, channelId);
            }
            case NE: {
                String tagId = single(row, action);
                return tagId != null && !isTagged(tagId, channelId);
            }
            case IN:
                for (String tagId : row.values()) {
                    if (isTagged(tagId, channelId)) {
                        return true;
                    }
                }
                return false;
            default:
                log.warn("Condition row of {}: CHANNEL_TAG does not support operator '{}'", label(action),
                        row.operatorText());
                return false;
        }
    }

    /** True iff the channel currently bears the tag (unknown tag = empty set = no). */
    private static boolean isTagged(String tagId, String channelId) {
        return ScopeResolver.strictTagChannelIds(tagId).contains(channelId);
    }

    /** Parses a Severity name, logging + returning {@code null} (fail closed) on an unknown one. */
    private static Severity parseSeverity(String name, Action action) {
        if (name == null) {
            return null;
        }
        try {
            return Severity.valueOf(ActionConditions.asciiUpper(name));
        } catch (IllegalArgumentException e) {
            log.warn("Condition row of {} has unknown severity '{}'; failing the condition",
                    label(action), name);
            return null;
        }
    }

    /**
     * The single scalar value an {@code =}/{@code !=}/{@code >=} row needs; a
     * missing value (or an array where a scalar belongs — the first element
     * is NOT silently picked) logs and returns {@code null}, which every
     * caller treats as a failed row.
     */
    private static String single(ActionConditions.Row row, Action action) {
        String value = row.single();
        if (value == null) {
            log.warn("Condition row of {}: {} needs a single scalar value; failing the condition",
                    label(action), row.field());
        }
        return value;
    }

    /** Identifies the action in warnings so an operator can find the bad condition. */
    private static String label(Action action) {
        if (action == null) {
            return "action (null)";
        }
        return "action " + action.getId() + " ('" + action.getName() + "')";
    }
}
