/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.service;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import org.openintegrationengine.plugins.sentinel.server.alert.ActionConditions;
import org.openintegrationengine.plugins.sentinel.server.alert.ServerAlertReach;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.server.db.ActionRepository;
import org.openintegrationengine.plugins.sentinel.server.db.AlertLifecycleTransaction;
import org.openintegrationengine.plugins.sentinel.server.db.MonitorRepository;
import org.openintegrationengine.plugins.sentinel.shared.model.Action;
import org.openintegrationengine.plugins.sentinel.shared.model.MaintenanceWindow;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.SubjectType;

/**
 * Renders Sentinel's whole configuration surface — monitors, alert actions,
 * maintenance windows — as one portable JSON document, and applies such a
 * document back onto a server. This is the entire body behind
 * {@code GET /export} and {@code POST /import}, so the servlet stays the thin
 * translate-and-delegate layer every other endpoint keeps it as.
 *
 * <p><b>Why this exists.</b> Every Sentinel installation is otherwise
 * hand-entered per environment. Export/import makes a monitor set promotable
 * dev → test → prod the way channels already are, and makes the document
 * itself a reviewable artifact that belongs in version control alongside the
 * infrastructure it watches.</p>
 *
 * <h2>Matching is by name, never by id</h2>
 *
 * <p>Sentinel's ids are database serials assigned per install: monitor 7 on
 * dev is an unrelated monitor 7 on prod, and a document promoted between them
 * cannot mean anything by "7". Names, by contrast, are what operators write,
 * what the UI sorts on, and — for monitors and actions — what the schema
 * enforces as UNIQUE. So the export drops entity ids and every audit stamp, and
 * the import matches each entry against the target's entities by name
 * (trimmed, case-insensitively — the same comparison
 * {@code MonitorService}/{@code ActionService} already use to reject duplicate
 * names, so import can never create a pair the editors would consider a
 * collision). A name that exists uniquely on the target is an update; a name
 * that does not is a create. Legacy monitor and action rows can have distinct literal
 * names that collide after normalization: export retains every row, and
 * import rejects ambiguous matches instead of choosing one recipient.</p>
 *
 * <p>Dropping the ids also makes the document diffable: two exports of the
 * same configuration are byte-identical, so a commit shows the configuration
 * change and nothing else. Timestamps and authorship are environment facts,
 * not configuration, and would otherwise churn every line on every export.</p>
 *
 * <p><b>Engine ids are kept as-is.</b> A monitor's {@code scopeId}, a window's
 * {@code scopeId}, a CHANNEL action's {@code channelId}, and the
 * CHANNEL/CHANNEL_GROUP/CHANNEL_TAG condition rows all hold the <i>engine's</i>
 * channel, group, and tag ids — which travel with a channel export and are
 * therefore the same on every environment a channel has been promoted to.
 * They are portable exactly because they are not Sentinel's serials.</p>
 *
 * <h2>Referential integrity</h2>
 *
 * <p>References to Sentinel database ids are translated to names on export
 * and resolved back to destination ids on import; they are never silently
 * dropped:</p>
 *
 * <ul>
 * <li>{@code Action.escalateToActionId} → {@code escalateToActionName}.
 * Targets are imported before dependent actions, including document entries
 * reached through destination-only links. Missing targets, rejected target
 * entries, ambiguous names, duplicates, and cyclic chains leave dependents untouched.
 * A deleted target has no name: its numeric reference is retained as an
 * unresolved diagnostic and import rejects that entry until corrected.</li>
 * <li>{@code Monitor.suppressedByMonitorId} → {@code suppressedByMonitorName}.
 * Monitors are imported in dependency order (repeated passes, parents before
 * children), so a document that creates both a parent and its child lands them
 * in the right order regardless of array order. A child whose parent resolves
 * to nothing — not on the target, not creatable from this document, or part of
 * a circular chain a hand-edited document introduced — is reported as skipped
 * with that reason. Importing it with the dependency quietly removed would
 * turn a suppressed monitor into a paging one at the exact moment its parent
 * fails.</li>
 * <li>{@code MONITOR} rows inside an action's {@code conditionJson}, whose
 * values are monitor ids ("this action belongs to these monitors"). An
 * unresolved name skips the whole action, for the same reason: an action whose
 * monitor condition silently stopped matching is an action that stops paging
 * without anyone noticing. Actions are imported after monitors so a monitor
 * created by the same document is available to name.</li>
 * </ul>
 *
 * <h2>Secrets</h2>
 *
 * <p>The export reads actions through {@link ActionService#list()}, the same
 * redacting path every other read uses, so every masked config slot — the SNS
 * credential fields and the credential-shaped WEBHOOK headers alike — leaves as
 * {@link ActionService#REDACTED}, and a stored credential can never reach a
 * file, a browser, or a git repository. That is the feature, not a limitation —
 * but it means the operator has work to do on the target, so the import result
 * names it per action:</p>
 *
 * <ul>
 * <li>A marker whose field <i>does</i> have a stored value behind it on this
 * server (detected through the target action's own redacted copy — the same
 * path, never around it) is passed through untouched, and
 * {@code ActionService.update} substitutes the stored value. Reported as
 * {@code secretsKept}: nothing to do.</li>
 * <li>A marker with nothing behind it on this server is stripped before the
 * service call and reported as {@code secretsRequired}. Import will not invent
 * a credential or store a placeholder that makes a broken action look
 * configured, so what happens next is whatever the service's own validation
 * says: where the field is mandatory (an SNS action under STATIC or ROLE auth)
 * {@code ActionService} rejects the incomplete definition and the entry is
 * reported as skipped carrying that message, and the operator creates the
 * action once here with its real credentials — from then on every import
 * updates the rest of its configuration and keeps the secret. Where it is
 * optional (a webhook's {@code Authorization} header) the action lands without
 * it, which is why the report says so per field and per action: it will not
 * deliver until the credential is entered here.</li>
 * </ul>
 *
 * <p>Secret detection is by value, not by field name: any config value equal to
 * the redaction marker is treated as a secret, at any depth. That matters
 * because the masked set is no longer a fixed list — a webhook's secret headers
 * are named by the operator — so matching on the marker stays correct as that
 * set grows, and needs nothing from {@code ActionService} but its public marker
 * constant. See {@link #planSecrets(String, String)}.</p>
 *
 * <h2>What import will and will not do</h2>
 *
 * <p>Every entity is written through {@link MonitorService},
 * {@link ActionService}, and {@link MaintenanceWindowService}
 * {@code create}/{@code update} — never through a repository — so an import
 * cannot introduce a monitor the editors would reject, cannot skip the audit
 * trail, and cannot bypass secret encryption. A service rejection becomes a
 * skipped entry carrying the service's own message rather than failing the
 * whole request: one bad entry in a fifty-entity document must not block the
 * other forty-nine.</p>
 *
 * <p>Import is <b>additive and idempotent</b>. It never deletes: an entity
 * present on the target and absent from the document is left alone, because
 * "not in this file" and "delete this" are different intentions and only one of
 * them is recoverable. An entity whose definition already matches the document
 * is reported as skipped/unchanged and not written at all — no audit noise, no
 * {@code updatedTime} churn — which is what makes re-running a completed import
 * report all-skipped. There is no enclosing transaction; a failure part way
 * through leaves the entries already applied in place, and re-running converges
 * because of that idempotence.</p>
 *
 * <p>Errors follow the plugin-wide convention: {@link IllegalArgumentException}
 * → 400, {@link NoSuchElementException} → 404 (mapped in the servlet). Only a
 * document that cannot be read at all — wrong shape, missing or unsupported
 * schema version — fails the request; everything else is reported per entry.</p>
 *
 * <p>For a caller with channel restrictions, every entry that is a Log
 * monitor, has a Log monitor's name, names one (in a suppression or in any
 * MONITOR condition row, whatever its operator), or would create or replace
 * an action that can receive Log alerts is skipped with one reason,
 * {@link #RESTRICTED_LOG_REASON}, and so is every entry that names a monitor
 * this server doesn't have, so the answer never tells such a caller whether a
 * Log monitor of some name exists. Monitors defined in the same document
 * count as existing for its actions. An entry already matching this server
 * is reported as unchanged, and other entries import as usual.</p>
 */
public final class ExportImportService {

    /**
     * Format version of the export document, stamped on export and required
     * on import.
     *
     * <p>Version 2 adds {@code escalateToActionName}; older servers must reject
     * it rather than silently discard an escalation reference they do not know.
     * Version 3 marks unresolved exported monitor ids with
     * {@code unresolvedMonitorIds}, so they cannot be mistaken for numeric names.
     * Version 1 remains accepted, but populated numeric escalation ids are
     * rejected per action because they cannot identify a destination safely.
     * The original format has ids and audit stamps removed,
     * monitor suppression carried as {@code suppressedByMonitorName}, action
     * {@code MONITOR} condition values carried as monitor names, secrets
     * carried as the redaction marker. Import accepts anything at or below
     * this number and refuses anything above it — a document from a newer
     * Sentinel may encode a reference this server does not know how to
     * resolve, and applying it half-understood is worse than refusing it.</p>
     */
    public static final int SCHEMA_VERSION = 3;

    /** Entity type of an {@link ImportEntry} sourced from {@code monitors}. */
    public static final String TYPE_MONITOR = "MONITOR";

    /** Entity type of an {@link ImportEntry} sourced from {@code actions}. */
    public static final String TYPE_ACTION = "ACTION";

    /** Entity type of an {@link ImportEntry} sourced from {@code maintenanceWindows}. */
    public static final String TYPE_MAINTENANCE_WINDOW = "MAINTENANCE_WINDOW";

    /** Outcome: no entity of that name existed here, so one was created. */
    public static final String OUTCOME_CREATED = "CREATED";

    /** Outcome: an entity of that name existed here and was rewritten. */
    public static final String OUTCOME_UPDATED = "UPDATED";

    /**
     * Outcome: nothing was written. Always paired with a reason — either
     * "already matches this server" or the validation/resolution failure that
     * stopped it.
     */
    public static final String OUTCOME_SKIPPED = "SKIPPED";

    /** Document key for the monitor array. */
    private static final String KEY_MONITORS = "monitors";

    /** Document key for the action array. */
    private static final String KEY_ACTIONS = "actions";

    /** Document key for the maintenance-window array. */
    private static final String KEY_WINDOWS = "maintenanceWindows";

    /** Document key carrying a monitor's suppression parent by name. */
    private static final String KEY_SUPPRESSED_BY_NAME = "suppressedByMonitorName";

    /** The {@code Monitor} column {@link #KEY_SUPPRESSED_BY_NAME} replaces. */
    private static final String FIELD_SUPPRESSED_BY_ID = "suppressedByMonitorId";

    /** Portable escalation reference; numeric action ids belong to the source database. */
    private static final String KEY_ESCALATE_TO_NAME = "escalateToActionName";
    private static final String FIELD_ESCALATE_TO_ID = "escalateToActionId";
    private static final String KEY_UNRESOLVED_MONITOR_IDS = "unresolvedMonitorIds";
    private static final String REASON_UNCHANGED = "Already matches this server";

    /** The one reason a caller with channel restrictions is given for every entry the class comment lists. */
    public static final String RESTRICTED_LOG_REASON = "Only users without channel restrictions can import an "
            + "entry that is, names or replaces a Log monitor or an action that can receive Log alerts, or that "
            + "names a monitor this server doesn't have; this entry was left untouched";

    /**
     * Columns stripped from every exported entity: database serials, audit
     * stamps, and the response-only {@code activeNow} flag
     * {@code MaintenanceWindowService} derives on read. Everything <i>not</i>
     * listed here is carried through, so a definition field added to a model
     * later travels without touching this class — while the fields that must
     * never travel are named explicitly, because dropping one is the failure
     * mode worth a compile-time-visible list.
     */
    private static final List<String> NON_PORTABLE_FIELDS =
            List.of("id", "createdBy", "createdTime", "updatedBy", "updatedTime", "activeNow");

    /**
     * Fields that hold a JSON document inside a JSON string. They are compared
     * as parsed trees rather than as text, so re-indentation or key reordering
     * by a hand-edited document does not read as a configuration change and
     * fill the diff with phantom updates.
     */
    private static final List<String> EMBEDDED_JSON_FIELDS = List.of("configJson", "conditionJson");

    private ExportImportService() {
    }

    // ========== Export ==========

    /**
     * Builds the export document: one JSON object carrying every monitor,
     * action, and maintenance window in portable form.
     *
     * <p>Shape:</p>
     * <pre>
     * {
     *   "schemaVersion": 3,
     *   "exportedAt": "2026-08-06T09:15:22.481Z",
     *   "monitors":           [ { ...definition, "suppressedByMonitorName": "Upstream down"|null } ],
     *   "actions":            [ { ...definition, secrets as the redaction marker } ],
     *   "maintenanceWindows": [ { ...definition } ]
     * }
     * </pre>
     *
     * <p>{@code exportedAt} is the server's clock at export, ISO-8601 UTC like
     * every other instant on this wire. It is not used to make decisions on
     * import — it exists so a document found in a repository a year from now
     * can be dated, and so a future format migration has an anchor beyond the
     * schema version.</p>
     *
     * <p>Actions come from {@link ActionService#list()}, so their secrets are
     * already the redaction marker before this method sees them. Nothing here
     * reads the action repository directly.</p>
     *
     * @return the export document, ready for {@code Json.write}
     */
    public static ObjectNode export() {
        return export(true);
    }

    /**
     * {@link #export()}, with or without the monitors whose subject is the
     * server (Log monitors). Without them, an action's MONITOR condition that
     * names one is exported as an unresolved id, so the document never names
     * a monitor the caller may not see.
     */
    public static ObjectNode export(boolean includeServerMonitors) {
        List<Monitor> all = MonitorService.list();
        MonitorIndex monitors = MonitorIndex.of(includeServerMonitors ? all : all.stream()
                .filter(monitor -> monitor.getMonitorType() != null
                        && monitor.getMonitorType().subjectType() == SubjectType.CHANNEL)
                .toList());

        ObjectNode root = Json.mapper().createObjectNode();
        root.put("schemaVersion", SCHEMA_VERSION);
        root.put("exportedAt", Instant.now().toString());

        ArrayNode monitorNodes = root.putArray(KEY_MONITORS);
        for (Monitor monitor : monitors.all()) {
            monitorNodes.add(monitorNode(monitor, monitors.nameOf(monitor.getSuppressedByMonitorId())));
        }

        ActionIndex actions = ActionIndex.of(ActionService.list());
        ArrayNode actionNodes = root.putArray(KEY_ACTIONS);
        for (Action action : actions.all()) {
            actionNodes.add(actionNode(action, monitors, actions));
        }

        ArrayNode windowNodes = root.putArray(KEY_WINDOWS);
        for (MaintenanceWindow window : MaintenanceWindowService.list()) {
            windowNodes.add(portable(window));
        }
        return root;
    }

    /**
     * Renders one monitor in portable form: the definition minus the
     * non-portable columns, with {@code suppressedByMonitorId} replaced by the
     * parent's name.
     *
     * <p>An explicit JSON {@code null} is written when there is no parent, so
     * the key is always present and its absence in a document is unambiguous
     * (a hand-written entry that omits it simply has no parent). If a parent
     * is missing from the export snapshot, retain its source id as an unresolved
     * diagnostic. Import rejects it rather than silently removing suppression.</p>
     */
    private static ObjectNode monitorNode(Monitor monitor, String parentName) {
        ObjectNode node = portable(monitor);
        if (parentName != null || monitor.getSuppressedByMonitorId() == null) {
            node.remove(FIELD_SUPPRESSED_BY_ID);
        }
        node.set(KEY_SUPPRESSED_BY_NAME, parentName == null ? NullNode.getInstance() : TextNode.valueOf(parentName));
        return node;
    }

    /**
     * Renders one already-redacted action in portable form, rewriting the
     * monitor ids inside its {@code MONITOR} condition rows to monitor names
     * and its escalation target to an action name.
     * Unresolved ids remain in the condition and are also marked explicitly:
     * without that marker, import could mistake an id for a numeric name.
     */
    private static ObjectNode actionNode(Action action, MonitorIndex monitors, ActionIndex actions) {
        Action target = actions.byId(action.getEscalateToActionId());
        String targetName = target == null ? null : target.getName();
        ObjectNode node = actionPolicyNode(action, targetName);
        if (action.getEscalateToActionId() != null && targetName == null) {
            // A deleted target has no portable name. Keep its unresolved source
            // reference so import rejects this entry instead of clearing it or
            // accidentally binding it to an unrelated destination action.
            node.put(FIELD_ESCALATE_TO_ID, action.getEscalateToActionId());
        }
        Set<String> unresolved = new LinkedHashSet<>();
        node.set("conditionJson", TextNode.valueOf(
                mapMonitorConditionValues(action.getConditionJson(), value -> {
                    String name = monitors.nameOf(value);
                    if (name == null || name.trim().isEmpty()) {
                        unresolved.add(value);
                        return null;
                    }
                    return name;
                })));
        if (!unresolved.isEmpty()) {
            ArrayNode ids = node.putArray(KEY_UNRESOLVED_MONITOR_IDS);
            unresolved.forEach(ids::add);
        }
        return node;
    }

    private static ObjectNode actionPolicyNode(Action action, String targetName) {
        ObjectNode node = portable(action);
        node.remove(FIELD_ESCALATE_TO_ID);
        node.set(KEY_ESCALATE_TO_NAME, targetName == null ? NullNode.getInstance() : TextNode.valueOf(targetName));
        return node;
    }

    /**
     * Serializes an entity to a tree and strips {@link #NON_PORTABLE_FIELDS}.
     * Going through the shared mapper (rather than writing each field by hand)
     * is deliberate: the portable shape is defined by subtraction, so a new
     * definition column is exported automatically and only the environment
     * columns need maintaining here.
     */
    private static ObjectNode portable(Object entity) {
        ObjectNode node = Json.mapper().valueToTree(entity);
        for (String field : NON_PORTABLE_FIELDS) {
            node.remove(field);
        }
        return node;
    }

    // ========== Import ==========

    /**
     * Applies an export document to this server.
     *
     * <p>Order is monitors → actions → windows, because an action's
     * {@code MONITOR} condition rows name monitors that the same document may
     * be creating. Within the monitors, dependency order is resolved by
     * repeated passes so suppression parents land before their children.</p>
     *
     * @param document the parsed request body (the servlet owns "a body is
     *                 required" and "the body is not JSON"; this method owns
     *                 "the body is not an export document")
     * @param userId   the acting user, stamped and audited by the services
     *                 this delegates to
     * @return one entry per document entity plus the created/updated/skipped
     *         totals
     * @throws IllegalArgumentException if the document is not an object, or
     *                                  carries a missing/unsupported
     *                                  {@code schemaVersion}, or holds a
     *                                  non-array where an entity list belongs
     */
    public static ImportResult importDocument(JsonNode document, int userId) {
        return importDocument(document, userId, false);
    }

    /**
     * @param restricted whether the caller has channel restrictions; see the
     *                   class comment for what such a caller may not import
     */
    public static ImportResult importDocument(JsonNode document, int userId, boolean restricted) {
        validateDocument(document);
        int schemaVersion = requireSchemaVersion(document);

        List<ImportEntry> entries = new ArrayList<>();
        MonitorIndex monitors = importMonitors(entityArray(document, KEY_MONITORS), userId, entries, restricted);
        importActions(entityArray(document, KEY_ACTIONS), monitors, userId, entries, restricted);
        importWindows(entityArray(document, KEY_WINDOWS), userId, entries);

        ImportResult result = new ImportResult();
        result.setSchemaVersion(schemaVersion);
        result.setExportedAt(textOrNull(document, "exportedAt"));
        result.setEntries(entries);
        result.setCreated(countOf(entries, OUTCOME_CREATED));
        result.setUpdated(countOf(entries, OUTCOME_UPDATED));
        result.setSkipped(countOf(entries, OUTCOME_SKIPPED));
        result.setSecretsNotice(secretsNotice(entries));
        return result;
    }

    /** Validates the document envelope without reading or writing any entities. */
    public static void validateDocument(JsonNode document) {
        if (document == null || !document.isObject()) {
            throw new IllegalArgumentException("The import body must be an export document (a JSON object)");
        }
        requireSchemaVersion(document);
        entityArray(document, KEY_MONITORS);
        entityArray(document, KEY_ACTIONS);
        entityArray(document, KEY_WINDOWS);
    }

    /**
     * Reads and range-checks {@code schemaVersion}. A document without one is
     * not an export document — most likely a bare monitor array or someone
     * else's JSON — and guessing at its shape would apply configuration the
     * operator never wrote.
     */
    private static int requireSchemaVersion(JsonNode document) {
        JsonNode node = document.get("schemaVersion");
        if (node == null || !node.canConvertToInt()) {
            throw new IllegalArgumentException(
                    "The import body is missing a numeric 'schemaVersion'; it does not look like a Sentinel export");
        }
        int version = node.asInt();
        if (version < 1) {
            throw new IllegalArgumentException("Unsupported export schemaVersion " + version);
        }
        if (version > SCHEMA_VERSION) {
            throw new IllegalArgumentException("This export was produced by a newer Sentinel (schemaVersion "
                    + version + "); this server understands up to " + SCHEMA_VERSION);
        }
        return version;
    }

    /**
     * Reads one entity list. Absent and JSON-null are both "this document
     * carries none of these" — a monitors-only document is a legitimate thing
     * to hand-write — while a present-but-not-an-array value is a malformed
     * document and fails the request rather than being silently ignored.
     */
    private static ArrayNode entityArray(JsonNode document, String key) {
        JsonNode node = document.get(key);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException("'" + key + "' must be a JSON array");
        }
        return (ArrayNode) node;
    }

    // ========== Import: monitors ==========

    /**
     * Imports the monitor list in dependency order and returns the resulting
     * name index, which the action pass needs to resolve {@code MONITOR}
     * condition rows.
     *
     * <p>The ordering is a repeated-pass loop rather than a sort: each monitor
     * must wait for document-defined ancestors to land successfully or be
     * unchanged, including ancestors reached through destination-only rows.
     * An old persisted definition cannot stand in for a rejected replacement.
     * A pass that lands nothing proves the remainder is unresolvable. That
     * also makes a circular chain —
     * only reachable through a hand-edited document, since
     * {@code MonitorService} rejects cycles on save — terminate as a reported
     * skip instead of spinning.</p>
     */
    private static MonitorIndex importMonitors(ArrayNode nodes, int userId, List<ImportEntry> entries,
            boolean restricted) {
        MonitorIndex index = MonitorIndex.of(MonitorService.list());
        if (nodes == null) {
            return index;
        }

        Set<String> documentNames = new LinkedHashSet<>();
        Map<String, Integer> nameCounts = new LinkedHashMap<>();
        Map<String, List<String>> dependents = new LinkedHashMap<>();
        for (JsonNode node : nodes) {
            String name = textOrNull(node, "name");
            if (!isBlank(name)) {
                String key = nameKey(name);
                documentNames.add(key);
                nameCounts.merge(key, 1, Integer::sum);
                String parentName = textOrNull(node, KEY_SUPPRESSED_BY_NAME);
                if (!isBlank(parentName)) {
                    dependents.computeIfAbsent(nameKey(parentName), ignored -> new ArrayList<>()).add(key);
                }
            }
        }
        for (Map.Entry<String, Integer> count : nameCounts.entrySet()) {
            if (count.getValue() > 1) {
                index.rejectName(count.getKey(), "is duplicated in this document after trimming and ignoring case");
            }
        }
        // Reject every document dependency on a collision before any write.
        // Otherwise a child processed first could reuse an old destination
        // row for a parent whose imported definition is about to be rejected.
        ArrayDeque<String> rejected = new ArrayDeque<>(index.unavailableNames());
        while (!rejected.isEmpty()) {
            for (String dependent : dependents.getOrDefault(rejected.removeFirst(), List.of())) {
                if (index.rejectName(dependent, "depends on an ambiguous monitor reference in this document")) {
                    rejected.addLast(dependent);
                }
            }
        }

        List<JsonNode> pending = new ArrayList<>();
        for (JsonNode node : nodes) {
            String name = textOrNull(node, "name");
            String problem = monitorReferenceProblem(node);
            if (problem == null) problem = index.unavailableReason(name);
            if (problem == null && restricted && touchesLog(node, name, index, documentNames)) {
                if (!isBlank(name)) index.rejectName(name, "was rejected during this import");
                entries.add(new ImportEntry(TYPE_MONITOR, name).skipped(RESTRICTED_LOG_REASON));
            } else if (problem == null) {
                pending.add(node);
            } else {
                index.rejectName(name, problem);
                entries.add(new ImportEntry(TYPE_MONITOR, name).skipped(
                        "Monitor '" + name + "' " + problem + "; this monitor was left untouched"));
            }
        }

        Set<String> resolvedNames = new LinkedHashSet<>();
        while (!pending.isEmpty()) {
            List<JsonNode> deferred = new ArrayList<>();
            boolean progressed = false;
            for (JsonNode node : pending) {
                String parentName = textOrNull(node, KEY_SUPPRESSED_BY_NAME);
                if ((!isBlank(parentName) && !index.has(parentName))
                        || hasUnresolvedMonitorDependency(node, index, documentNames, resolvedNames)) {
                    deferred.add(node);
                    continue;
                }
                ImportEntry entry = applyMonitor(node, index, userId);
                entries.add(entry);
                if (!OUTCOME_SKIPPED.equals(entry.getOutcome()) || REASON_UNCHANGED.equals(entry.getReason())) {
                    resolvedNames.add(nameKey(entry.getName()));
                } else if (!isBlank(entry.getName())) {
                    index.rejectName(entry.getName(), "was rejected during this import");
                }
                progressed = true;
            }
            if (!progressed) {
                for (JsonNode node : deferred) {
                    String name = textOrNull(node, "name");
                    entries.add(new ImportEntry(TYPE_MONITOR, name).skipped(
                            unresolvedParentReason(textOrNull(node, KEY_SUPPRESSED_BY_NAME), documentNames, index)));
                    if (!isBlank(name)) index.rejectName(name, "was rejected during this import");
                }
                break;
            }
            pending = deferred;
        }
        return index;
    }

    /**
     * Whether a monitor entry is one a caller with channel restrictions may not
     * import: a Log monitor, one with a Log monitor's name, or one suppressed
     * by a Log monitor or by a monitor neither this server nor this document
     * has. An entry that can't be read isn't; the import reports it.
     */
    private static boolean touchesLog(JsonNode node, String name, MonitorIndex index, Set<String> documentNames) {
        Monitor incoming;
        try {
            incoming = readMonitor(node);
        } catch (Exception unreadable) {
            return false;
        }
        if (incoming == null || !isChannelMonitor(incoming) || isLogMonitor(index.storedByName(name))) {
            return true;
        }
        String parentName = textOrNull(node, KEY_SUPPRESSED_BY_NAME);
        if (isBlank(parentName)) {
            return false;
        }
        Monitor parent = index.storedByName(parentName);
        return parent == null ? !documentNames.contains(nameKey(parentName)) : isLogMonitor(parent);
    }

    private static boolean isChannelMonitor(Monitor monitor) {
        return monitor.getMonitorType() != null && monitor.getMonitorType().subjectType() == SubjectType.CHANNEL;
    }

    private static boolean isLogMonitor(Monitor monitor) {
        return monitor != null && !isChannelMonitor(monitor);
    }

    /** Follow existing links by id, as with destination-only action escalation chains. */
    private static boolean hasUnresolvedMonitorDependency(JsonNode node, MonitorIndex monitors,
            Set<String> documentNames, Set<String> resolvedNames) {
        String parentName = textOrNull(node, KEY_SUPPRESSED_BY_NAME);
        if (isBlank(parentName)) return false;
        if (documentNames.contains(nameKey(parentName)) && !resolvedNames.contains(nameKey(parentName))) {
            return true;
        }
        Set<Integer> visited = new LinkedHashSet<>();
        Monitor parent = monitors.byName(parentName);
        while (parent != null && visited.add(parent.getId())) {
            String key = nameKey(parent.getName());
            if (documentNames.contains(key) && !resolvedNames.contains(key)) return true;
            parent = monitors.byId(parent.getSuppressedByMonitorId());
        }
        return false;
    }

    /**
     * Distinguishes a missing parent from an unresolved document entry, which
     * may be reached through a destination-only suppression chain.
     */
    private static String unresolvedParentReason(String parentName, Set<String> documentNames, MonitorIndex index) {
        String quoted = "'" + (parentName == null ? "" : parentName) + "'";
        if (parentName != null && documentNames.contains(nameKey(parentName))) {
            return "Suppressing monitor " + quoted + " is defined in this document but could not be imported"
                    + " (its own entry was skipped, or the suppression chain is circular);"
                    + " the dependency was not dropped, so this monitor was left untouched";
        }
        if (index.has(parentName)) {
            return "Suppression chain starting at " + quoted
                    + " could not be resolved (a referenced entry was skipped, or the chain is circular);"
                    + " this monitor was left untouched";
        }
        return "Suppressing monitor " + quoted + " does not exist on this server and is not defined in this"
                + " document; the dependency was not dropped, so this monitor was left untouched";
    }

    /**
     * Creates, updates, or skips one monitor. The unchanged comparison happens
     * in the document's own name space — both sides rendered by
     * {@link #monitorNode} — so a monitor whose only difference is its
     * environment's serial ids never reads as changed.
     */
    private static ImportEntry applyMonitor(JsonNode node, MonitorIndex index, int userId) {
        String name = textOrNull(node, "name");
        ImportEntry entry = new ImportEntry(TYPE_MONITOR, name);
        if (isBlank(name)) {
            return entry.skipped("Entry has no name; monitors are matched by name");
        }
        String problem = index.unavailableReason(name);
        if (problem != null) {
            return entry.skipped("Monitor '" + name + "' " + problem + "; this monitor was left untouched");
        }

        Monitor incoming;
        try {
            incoming = readMonitor(node);
        } catch (Exception e) {
            return entry.skipped("Not a valid monitor definition: " + rootMessage(e));
        }
        incoming.setId(null);
        incoming.setName(incoming.getName().trim());

        String parentName = textOrNull(node, KEY_SUPPRESSED_BY_NAME);
        problem = index.unavailableReferenceReason(parentName);
        if (problem != null) {
            return entry.skipped("Suppressing monitor '" + parentName + "' " + problem
                    + "; this monitor was left untouched");
        }
        Monitor parent = isBlank(parentName) ? null : index.byName(parentName);
        if (!isBlank(parentName) && parent == null) {
            // Unreachable via importMonitors, which defers until the parent is
            // in the index; kept so a future caller cannot lose the dependency.
            return entry.skipped("Suppressing monitor '" + parentName + "' could not be resolved on this server");
        }
        Monitor existing = index.byName(name);
        incoming.setSuppressedByMonitorId(parent == null ? null : parent.getId());
        boolean unchanged = existing != null && sameDefinition(
                monitorNode(incoming, parent == null ? null : parent.getName()),
                monitorNode(existing, index.nameOf(existing.getSuppressedByMonitorId())));
        Map<Integer, Monitor> references = new TreeMap<>();
        collectMonitorChain(parent, index, references);
        if (existing != null) references.put(existing.getId(), existing);
        Monitor[] saved = new Monitor[1];
        try {
            AlertLifecycleTransaction.execute(afterCommit -> {
                lockAndValidateReferences(references, referenceIds(existing == null ? null : existing.getId(),
                        parent == null ? null : parent.getId()), Map.of(), Set.of());
                if (!unchanged) {
                    saved[0] = existing == null
                            ? MonitorService.create(incoming, userId, afterCommit::add)
                            : MonitorService.update(existing.getId(), incoming, userId, afterCommit::add);
                }
            });
            if (saved[0] != null) index.put(saved[0]);
            return unchanged ? entry.skipped(REASON_UNCHANGED) : existing == null ? entry.created() : entry.updated();
        } catch (IllegalArgumentException | NoSuchElementException e) {
            return entry.skipped(rootMessage(e));
        }
    }

    /**
     * Reads one monitor entry the way the import saves it. The check of what a
     * caller with channel restrictions may import reads entries with this too,
     * so the check and the import cannot disagree about an entry's type.
     *
     * @return the monitor as the import would save it
     * @throws JsonProcessingException  when the entry is not a monitor definition
     * @throws IllegalArgumentException when Jackson rejects the entry outright
     */
    public static Monitor readMonitor(JsonNode node) throws JsonProcessingException {
        return Json.mapper().treeToValue(node, Monitor.class);
    }

    private static String monitorReferenceProblem(JsonNode node) {
        if (node != null && node.hasNonNull(FIELD_SUPPRESSED_BY_ID)) {
            return "Source suppressedByMonitorId cannot be resolved safely; replace it with"
                    + " suppressedByMonitorName before importing";
        }
        JsonNode parent = node == null ? null : node.get(KEY_SUPPRESSED_BY_NAME);
        if (parent != null && !parent.isNull() && (!parent.isTextual() || parent.asText().isBlank())) {
            return "suppressedByMonitorName must be a non-blank monitor name or null";
        }
        return null;
    }

    // ========== Import: actions ==========

    /**
     * Resolve escalation targets before their dependents, independent of array
     * order. A target defined in this document must land successfully (or be
     * unchanged); a rejected replacement must not silently reuse its old row.
     * Cycles and self references are reported without partially writing them.
     */
    private static void importActions(ArrayNode nodes, MonitorIndex monitors, int userId,
            List<ImportEntry> entries, boolean restricted) {
        if (nodes == null) {
            return;
        }
        ActionIndex actions = ActionIndex.of(ActionService.list());
        Map<String, Integer> nameCounts = new LinkedHashMap<>();
        for (JsonNode node : nodes) {
            nameCounts.merge(nameKey(textOrNull(node, "name")), 1, Integer::sum);
        }
        List<JsonNode> pending = new ArrayList<>();
        for (JsonNode node : nodes) {
            String name = textOrNull(node, "name");
            String problem = actionReferenceProblem(node);
            if (nameCounts.get(nameKey(name)) > 1) {
                problem = "Duplicate action name in this document; rename or remove the duplicate entries";
            }
            if (problem == null && actions.isAmbiguous(name)) {
                problem = ambiguousActionName("Action", name);
            }
            String targetName = textOrNull(node, KEY_ESCALATE_TO_NAME);
            if (problem == null && actions.isAmbiguous(targetName)) {
                problem = ambiguousActionName("Escalation target", targetName);
            }
            if (restricted && node != null && node.has(KEY_UNRESOLVED_MONITOR_IDS)) {
                // A restricted export marks a Log monitor's id this way.
                problem = RESTRICTED_LOG_REASON;
            }
            if (problem != null) {
                entries.add(new ImportEntry(TYPE_ACTION, name).skipped(problem));
            } else {
                pending.add(node);
            }
        }
        Set<String> resolvedNames = new LinkedHashSet<>();
        while (!pending.isEmpty()) {
            List<JsonNode> deferred = new ArrayList<>();
            for (JsonNode node : pending) {
                if (hasUnresolvedActionDependency(node, actions, nameCounts.keySet(), resolvedNames)) {
                    deferred.add(node);
                    continue;
                }
                ImportEntry entry = applyAction(node, actions, monitors, userId, restricted);
                entries.add(entry);
                if (!OUTCOME_SKIPPED.equals(entry.getOutcome()) || REASON_UNCHANGED.equals(entry.getReason())) {
                    resolvedNames.add(nameKey(entry.getName()));
                }
            }
            if (deferred.size() == pending.size()) {
                for (JsonNode node : deferred) {
                    entries.add(new ImportEntry(TYPE_ACTION, textOrNull(node, "name")).skipped(
                            "Escalation chain starting at '" + textOrNull(node, KEY_ESCALATE_TO_NAME)
                            + "' could not be resolved (a referenced entry was skipped, or the chain is circular);"
                            + " this action was left untouched"));
                }
                break;
            }
            pending = deferred;
        }
    }

    private static String ambiguousActionName(String kind, String name) {
        return kind + " '" + name + "' matches multiple actions on this server after trimming and ignoring case;"
                + " rename those actions before importing; this action was left untouched";
    }

    /**
     * A destination-only action can lead back into this document. Wait for every
     * such replacement, not just the named first hop: evaluating the old chain
     * could reject a valid rewire as circular, or silently reuse a failed update.
     * Existing links are followed by id so ambiguous names never select a row.
     */
    private static boolean hasUnresolvedActionDependency(JsonNode node, ActionIndex actions,
            Set<String> documentNames, Set<String> resolvedNames) {
        String targetName = textOrNull(node, KEY_ESCALATE_TO_NAME);
        if (targetName == null) {
            return false;
        }
        if (documentNames.contains(nameKey(targetName)) && !resolvedNames.contains(nameKey(targetName))) {
            return true;
        }
        Set<Integer> visited = new LinkedHashSet<>();
        Action target = actions.byName(targetName);
        while (target != null && visited.add(target.getId())) {
            String key = nameKey(target.getName());
            if (documentNames.contains(key) && !resolvedNames.contains(key)) {
                return true;
            }
            target = actions.byId(target.getEscalateToActionId());
        }
        return false;
    }

    private static String actionReferenceProblem(JsonNode node) {
        // Export only emits this key for unresolved source references. Its
        // presence is enough to reject, even if someone damaged its contents.
        if (node != null && node.has(KEY_UNRESOLVED_MONITOR_IDS)) {
            return "Export contains unresolved monitor IDs; fix the action's monitor conditions on the source"
                    + " and export again, or replace them with intended monitor names and remove unresolvedMonitorIds;"
                    + " this action was left untouched";
        }
        if (node != null && node.hasNonNull(FIELD_ESCALATE_TO_ID)) {
            return "Numeric escalateToActionId belongs to the source server and cannot be resolved safely;"
                    + " replace it with escalateToActionName before importing";
        }
        JsonNode target = node == null ? null : node.get(KEY_ESCALATE_TO_NAME);
        if (target != null && !target.isNull() && (!target.isTextual() || target.asText().isBlank())) {
            return "escalateToActionName must be a non-blank action name or null";
        }
        return null;
    }

    /**
     * Creates, updates, or skips one action, classifying its secrets and
     * resolving its monitor condition rows on the way.
     *
     * <p>The unchanged comparison uses resolved destination ids for monitor
     * conditions and escalation targets. Existing monitor values are compared
     * as trimmed text, matching the runtime without parsing them as integers:
     * exporting them to names could disguise a dangling id as a numeric
     * monitor name or erase a runtime-significant leading zero.
     * Config remains untouched for comparison, so exported secret markers
     * compare with the existing action's redacted config.</p>
     */
    private static ImportEntry applyAction(JsonNode node, ActionIndex actions, MonitorIndex monitors,
            int userId, boolean restricted) {
        String name = textOrNull(node, "name");
        ImportEntry entry = new ImportEntry(TYPE_ACTION, name);
        if (isBlank(name)) {
            return entry.skipped("Entry has no name; actions are matched by name");
        }

        Action incoming;
        try {
            incoming = Json.mapper().treeToValue(node, Action.class);
        } catch (Exception e) {
            return entry.skipped("Not a valid action definition: " + rootMessage(e));
        }
        incoming.setId(null);

        Action existing = actions.byName(name);
        String targetName = textOrNull(node, KEY_ESCALATE_TO_NAME);
        Action target = actions.byName(targetName);
        if (targetName != null && target == null) {
            return entry.skipped("Escalation target '" + targetName
                    + "' does not exist on this server; this action was left untouched");
        }
        if (hasEscalationCycle(existing, target, actions)) {
            return entry.skipped("Escalation target chain is circular; this action was left untouched");
        }
        incoming.setEscalateToActionId(target == null ? null : target.getId());
        if (restricted && namesLogOrMissingMonitor(incoming.getConditionJson(), monitors)) {
            return entry.skipped(RESTRICTED_LOG_REASON);
        }
        List<String> ambiguousMonitors = new ArrayList<>();
        List<String> unresolved = new ArrayList<>();
        Map<Integer, Monitor> monitorReferences = new TreeMap<>();
        Set<Integer> namedMonitors = new LinkedHashSet<>();
        String resolvedCondition = mapMonitorConditionValues(incoming.getConditionJson(), value -> {
            String problem = monitors.unavailableReferenceReason(value);
            if (problem != null) {
                ambiguousMonitors.add("'" + value + "' " + problem);
                return null;
            }
            Integer id = monitors.idOf(value);
            if (id == null) {
                unresolved.add(value);
                return null;
            }
            namedMonitors.add(id);
            collectMonitorChain(monitors.byId(id), monitors, monitorReferences);
            return String.valueOf(id);
        });
        // Both sides now refer to destination ids. The runtime compares
        // trimmed scalar text, so JSON 1 and " 1 " match "1", but "01"
        // does not. Never translate existing values through monitor names.
        ObjectNode incomingPolicy = portable(incoming);
        incomingPolicy.put("conditionJson", resolvedCondition);
        ObjectNode existingPolicy = existing == null ? null : portable(existing);
        if (existingPolicy != null) {
            existingPolicy.put("conditionJson",
                    mapMonitorConditionValues(existing.getConditionJson(), String::trim));
        }
        boolean unchanged = existingPolicy != null && sameDefinition(incomingPolicy, existingPolicy);

        // Secret classification runs even for an unchanged or about-to-be-
        // skipped action: "this action is already here and its key is already
        // stored" is exactly the reassurance the operator came for.
        SecretPlan secrets = planSecrets(incoming.getConfigJson(),
                existing == null ? null : existing.getConfigJson());
        entry.setSecretsKept(secrets.kept);
        entry.setSecretsRequired(secrets.required);
        entry.setSecretsNote(secretsNote(secrets.kept, secrets.required));

        // Even an apparently unchanged action must not bless an ambiguous
        // or missing name: escalation dependents treat "unchanged" as a
        // resolved target, and unresolved numeric names can resemble old ids.
        if (!ambiguousMonitors.isEmpty()) {
            return entry.skipped("MONITOR condition references cannot be resolved safely: "
                    + String.join(", ", ambiguousMonitors) + "; this action was left untouched");
        }
        if (!unresolved.isEmpty()) {
            return entry.skipped("MONITOR condition rows name monitor(s) that do not exist on this server: "
                    + String.join(", ", unresolved)
                    + "; the condition was not widened, so this action was left untouched");
        }
        Action resolved = new Action();
        resolved.setConditionJson(resolvedCondition);
        if (restricted && !unchanged) {
            // This document's monitors are in by now.
            ServerAlertReach reach = ServerAlertReach.of(MonitorService.list());
            if (reach.namesLog(resolved) || (existing != null && reach.namesLog(existing))) {
                return entry.skipped(RESTRICTED_LOG_REASON);
            }
        }
        if (!unchanged && existing != null && !secrets.kept.isEmpty() && ServerAlertReach.mayNameLog(resolved)) {
            // This document's monitors are in by now.
            ServerAlertReach reach = ServerAlertReach.of(MonitorService.list());
            if (reach.namesLog(resolved) && !reach.namesLog(existing)) {
                // Those values were chosen for an action that never got Log alerts.
                return entry.skipped("This action would now receive Log alerts, so it can't keep the stored "
                        + String.join(", ", secrets.kept) + " of the action it replaces; supply them in the import "
                        + "document. This action was left untouched");
            }
        }
        if (!unchanged && !secrets.required.isEmpty()) {
            // Dropping an unavailable body template can replace a carefully
            // limited payload with the full alert; dropping an auth header can
            // send it unauthenticated. Preserve the whole action until every
            // exported secret can be kept or supplied explicitly.
            return entry.skipped("Required secrets are not stored on this server: "
                    + String.join(", ", secrets.required)
                    + "; supply them in the import document or configure the action on this server before retrying");
        }

        incoming.setConditionJson(resolvedCondition);
        incoming.setConfigJson(secrets.configJson);

        Map<Integer, Action> actionReferences = new TreeMap<>();
        for (Action next = target; next != null && !actionReferences.containsKey(next.getId());
                next = actions.byId(next.getEscalateToActionId())) {
            actionReferences.put(next.getId(), next);
        }
        if (existing != null) actionReferences.put(existing.getId(), existing);
        Action[] saved = new Action[1];
        try {
            AlertLifecycleTransaction.execute(afterCommit -> {
                lockAndValidateReferences(monitorReferences, namedMonitors, actionReferences,
                        referenceIds(existing == null ? null : existing.getId(), target == null ? null : target.getId()));
                if (!unchanged) {
                    saved[0] = existing == null
                            ? ActionService.create(incoming, userId, afterCommit::add)
                            : ActionService.update(existing.getId(), incoming, userId, afterCommit::add);
                }
            });
            if (saved[0] != null) actions.put(saved[0]);
            return unchanged ? entry.skipped(REASON_UNCHANGED) : existing == null ? entry.created() : entry.updated();
        } catch (IllegalArgumentException | NoSuchElementException e) {
            return entry.skipped(rootMessage(e));
        }
    }

    /**
     * Whether any MONITOR condition row, whatever its operator, names a Log
     * monitor or a name no monitor here has (this document's included).
     */
    private static boolean namesLogOrMissingMonitor(String conditionJson, MonitorIndex monitors) {
        boolean[] found = {false};
        mapMonitorConditionValues(conditionJson, value -> {
            Monitor named = monitors.storedByName(value);
            found[0] |= named == null || isLogMonitor(named);
            return null;
        });
        return found[0];
    }

    private static void collectMonitorChain(Monitor monitor, MonitorIndex index, Map<Integer, Monitor> references) {
        while (monitor != null && !references.containsKey(monitor.getId())) {
            references.put(monitor.getId(), monitor);
            monitor = index.byId(monitor.getSuppressedByMonitorId());
        }
    }

    private static Set<Integer> referenceIds(Integer... ids) {
        Set<Integer> present = new LinkedHashSet<>();
        for (Integer id : ids) if (id != null) present.add(id);
        return present;
    }

    /**
     * Lock in one order, then recheck the snapshot used for prerequisite ordering
     * and name resolution. Holding every referenced row prevents rename/delete or
     * chain rewrites between this check and the entry's write (including unchanged
     * entries that unlock later dependents). A changed snapshot needs a fresh retry.
     */
    private static void lockAndValidateReferences(Map<Integer, Monitor> monitors, Set<Integer> namedMonitors,
            Map<Integer, Action> actions, Set<Integer> namedActions) {
        monitors.keySet().forEach(MonitorRepository::lockMonitor);
        actions.keySet().forEach(ActionRepository::lockAction);
        if (!monitors.isEmpty()) {
            MonitorIndex current = MonitorIndex.of(MonitorService.list());
            for (Monitor expected : monitors.values()) {
                Monitor actual = current.byId(expected.getId());
                if (actual == null || !portable(expected).equals(portable(actual))
                        || (namedMonitors.contains(expected.getId()) && current.byName(expected.getName()) != actual)) {
                    throw new IllegalArgumentException("Monitor '" + expected.getName()
                            + "' changed during import; retry with the current configuration");
                }
            }
        }
        if (!actions.isEmpty()) {
            ActionIndex current = ActionIndex.of(ActionService.list());
            for (Action expected : actions.values()) {
                Action actual = current.byId(expected.getId());
                if (actual == null || !portable(expected).equals(portable(actual))
                        || (namedActions.contains(expected.getId()) && current.byName(expected.getName()) != actual)) {
                    throw new IllegalArgumentException("Action '" + expected.getName()
                            + "' changed during import; retry with the current configuration");
                }
            }
        }
    }

    /** Include destination-only links when checking a newly resolved chain. */
    private static boolean hasEscalationCycle(Action existing, Action target, ActionIndex actions) {
        Set<Integer> visited = new LinkedHashSet<>();
        if (existing != null) {
            visited.add(existing.getId());
        }
        while (target != null) {
            if (!visited.add(target.getId())) {
                return true;
            }
            target = actions.byId(target.getEscalateToActionId());
        }
        return false;
    }

    // ========== Import: maintenance windows ==========

    /**
     * Imports the maintenance-window list.
     *
     * <p>Window names, unlike monitor and action names, carry no UNIQUE
     * constraint, so the index is name → all matches. A name matching more
     * than one existing window is ambiguous under a name-matching import and
     * is reported as skipped rather than resolved by picking one: guessing
     * which of two identically named windows the operator meant could silence
     * the wrong channels.</p>
     */
    private static void importWindows(ArrayNode nodes, int userId, List<ImportEntry> entries) {
        if (nodes == null) {
            return;
        }
        Map<String, List<MaintenanceWindow>> byName = new LinkedHashMap<>();
        for (MaintenanceWindow window : MaintenanceWindowService.list()) {
            byName.computeIfAbsent(nameKey(window.getName()), k -> new ArrayList<>()).add(window);
        }
        for (JsonNode node : nodes) {
            entries.add(applyWindow(node, byName, userId));
        }
    }

    /** Creates, updates, or skips one maintenance window. */
    private static ImportEntry applyWindow(JsonNode node, Map<String, List<MaintenanceWindow>> byName,
            int userId) {
        String name = textOrNull(node, "name");
        ImportEntry entry = new ImportEntry(TYPE_MAINTENANCE_WINDOW, name);
        if (isBlank(name)) {
            return entry.skipped("Entry has no name; maintenance windows are matched by name");
        }

        MaintenanceWindow incoming;
        try {
            incoming = Json.mapper().treeToValue(node, MaintenanceWindow.class);
        } catch (Exception e) {
            return entry.skipped("Not a valid maintenance window definition: " + rootMessage(e));
        }
        incoming.setId(null);
        incoming.setActiveNow(null);

        List<MaintenanceWindow> matches = byName.getOrDefault(nameKey(name), List.of());
        if (matches.size() > 1) {
            return entry.skipped(matches.size() + " maintenance windows on this server are named '" + name
                    + "'; import matches on name and cannot choose between them — rename them and re-import");
        }
        MaintenanceWindow existing = matches.isEmpty() ? null : matches.get(0);
        if (existing != null && sameDefinition(portable(incoming), portable(existing))) {
            return entry.skipped(REASON_UNCHANGED);
        }

        try {
            if (existing == null) {
                byName.put(nameKey(name), List.of(MaintenanceWindowService.create(incoming, userId)));
                return entry.created();
            }
            byName.put(nameKey(name),
                    List.of(MaintenanceWindowService.update(existing.getId(), incoming, userId)));
            return entry.updated();
        } catch (IllegalArgumentException | NoSuchElementException e) {
            return entry.skipped(rootMessage(e));
        }
    }

    // ========== Secrets ==========

    /**
     * What to do about one action's secrets: which markers the target can
     * satisfy from its own stored config, which the operator has to enter
     * here, and the config to actually send to {@link ActionService} once the
     * unsatisfiable ones are removed.
     */
    private static final class SecretPlan {

        private final List<String> kept = new ArrayList<>();
        private final List<String> required = new ArrayList<>();
        private String configJson;
    }

    /**
     * Classifies every redaction marker in an incoming action config against
     * the target action's own redacted config, and strips the markers nothing
     * on this server can satisfy.
     *
     * <p><b>Detection is by value, not by field name.</b> The marker is
     * {@link ActionService}'s public contract; its list of masked slots is
     * private and no longer even a fixed list — a WEBHOOK action's secret
     * headers are named by the operator, so they are discovered per document.
     * Matching on the marker value therefore stays correct as that set grows,
     * and needs nothing from {@code ActionService} but the constant.</p>
     *
     * <p>Both configs are walked <b>in parallel</b>, descending into nested
     * objects together, so a marker at {@code headers.Authorization} is
     * checked against {@code headers.Authorization} on the target and not
     * against some same-named key elsewhere. A marker the target also masks is
     * left in place — {@code ActionService.update} substitutes the stored
     * value — and a marker the target cannot match is removed, because a
     * marker with nothing behind it carries no information and
     * {@code ActionService} would reject it with a message about markers
     * rather than the per-type validation message that tells the operator
     * which field to go enter.</p>
     *
     * <p>Reported paths are dotted for readability ({@code headers.Authorization}).
     * They are labels for the operator, never used to navigate — removal
     * happens against the parent node the walk is already standing on, so a
     * header name containing a dot cannot mis-target.</p>
     *
     * @param incomingConfigJson the document's config for this action
     * @param existingRedactedConfigJson the target action's config as
     *        {@link ActionService#list()} redacted it, or {@code null} when no
     *        action of that name exists here yet (every marker is then
     *        unsatisfiable by definition)
     * @return the classification plus the config to send onward
     */
    private static SecretPlan planSecrets(String incomingConfigJson, String existingRedactedConfigJson) {
        SecretPlan plan = new SecretPlan();
        plan.configJson = incomingConfigJson;
        if (isBlank(incomingConfigJson)) {
            return plan;
        }
        JsonNode incoming;
        JsonNode existing = null;
        try {
            incoming = Json.mapper().readTree(incomingConfigJson);
            if (!isBlank(existingRedactedConfigJson)) {
                existing = Json.mapper().readTree(existingRedactedConfigJson);
            }
        } catch (Exception e) {
            return plan; // unparseable: nothing to classify, validation speaks next
        }
        if (!incoming.isObject()) {
            return plan;
        }
        if (planSecrets((ObjectNode) incoming, existing, "", plan)) {
            plan.configJson = Json.write(incoming);
        }
        return plan;
    }

    /**
     * One level of the parallel walk. Returns whether anything was removed, so
     * the caller only re-serializes a config it actually changed.
     */
    private static boolean planSecrets(ObjectNode incoming, JsonNode existing, String prefix, SecretPlan plan) {
        List<String> unsatisfiable = new ArrayList<>();
        boolean removed = false;
        Iterator<Map.Entry<String, JsonNode>> it = incoming.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> field = it.next();
            String path = prefix.isEmpty() ? field.getKey() : prefix + "." + field.getKey();
            JsonNode value = field.getValue();
            JsonNode counterpart = existing != null && existing.isObject() ? existing.get(field.getKey()) : null;
            if (value.isObject()) {
                removed |= planSecrets((ObjectNode) value, counterpart, path, plan);
            } else if (value.isTextual() && ActionService.REDACTED.equals(value.asText())) {
                if (counterpart != null && counterpart.isTextual()
                        && ActionService.REDACTED.equals(counterpart.asText())) {
                    plan.kept.add(path);
                } else {
                    plan.required.add(path);
                    unsatisfiable.add(field.getKey());
                }
            }
        }
        // Removed after the walk rather than through the iterator: mutating a
        // node while iterating its own field set is the kind of subtlety that
        // survives review and fails in production.
        for (String field : unsatisfiable) {
            incoming.remove(field);
            removed = true;
        }
        return removed;
    }

    /**
     * The per-action sentence the operator reads. States what was kept and
     * what has to be entered here, in the imperative, because the whole point
     * of naming the fields is that someone has to go type them.
     */
    private static String secretsNote(List<String> kept, List<String> required) {
        if (kept.isEmpty() && required.isEmpty()) {
            return null;
        }
        StringBuilder note = new StringBuilder("Secrets are never exported. ");
        if (!kept.isEmpty()) {
            note.append(String.join(", ", kept))
                    .append(kept.size() == 1 ? " was kept" : " were kept")
                    .append(" from the action already stored on this server. ");
        }
        if (!required.isEmpty()) {
            note.append("Supply ").append(String.join(", ", required))
                    .append(" in the import document or configure the action on this server before retrying.");
        }
        return note.toString().trim();
    }

    /**
     * One banner-sized summary naming every action still waiting on a secret,
     * so the UI can surface the follow-up work without walking the entry list
     * itself. {@code null} when nothing needs re-entering.
     */
    private static String secretsNotice(List<ImportEntry> entries) {
        List<String> names = new ArrayList<>();
        for (ImportEntry entry : entries) {
            if (!entry.getSecretsRequired().isEmpty()) {
                names.add(entry.getName());
            }
        }
        if (names.isEmpty()) {
            return null;
        }
        return "Secrets export as the redaction marker and must be entered on this server. "
                + "Re-enter the credentials for: " + String.join(", ", names) + ".";
    }

    // ========== Condition rewriting ==========

    /**
     * Walks an action's condition array and rewrites the value of every
     * {@code MONITOR} row through {@code rewrite}, handling both the scalar
     * form ({@code =}, {@code !=}) and the array form ({@code IN}).
     *
     * <p>{@code rewrite} returns {@code null} to mean "leave this value
     * alone", which is how both directions report a value they could not
     * translate: export leaves a stale id in place, and import leaves the name
     * in place after recording it as unresolved. Nothing is ever removed —
     * dropping a condition row silently widens what the action matches.</p>
     *
     * <p>Null, container and blank values remain untouched. The runtime ignores
     * these members in an {@code IN} list; they are not monitor references.</p>
     *
     * <p>Anything that is not a condition array is returned untouched;
     * {@code ActionService.validateCondition} owns rejecting a malformed
     * one.</p>
     */
    private static String mapMonitorConditionValues(String conditionJson, UnaryOperator<String> rewrite) {
        if (isBlank(conditionJson)) {
            return conditionJson;
        }
        JsonNode condition;
        try {
            condition = Json.mapper().readTree(conditionJson);
        } catch (Exception e) {
            return conditionJson;
        }
        if (!condition.isArray()) {
            return conditionJson;
        }
        boolean rewritten = false;
        for (JsonNode row : condition) {
            // The dispatcher's reading of the field (ActionConditions), so a field it
            // wouldn't call MONITOR isn't translated here either.
            if (ActionConditions.row(row).field() != ActionConditions.Field.MONITOR) {
                continue;
            }
            JsonNode value = row.get("value");
            if (value == null || value.isNull()) {
                continue;
            }
            if (value.isArray()) {
                ArrayNode values = (ArrayNode) value;
                for (int i = 0; i < values.size(); i++) {
                    JsonNode element = values.get(i);
                    if (!isMonitorReferenceValue(element)) continue;
                    String next = rewrite.apply(element.asText());
                    if (next != null) {
                        values.set(i, TextNode.valueOf(next));
                        rewritten = true;
                    }
                }
            } else if (isMonitorReferenceValue(value)) {
                String next = rewrite.apply(value.asText());
                if (next != null) {
                    ((ObjectNode) row).set("value", TextNode.valueOf(next));
                    rewritten = true;
                }
            }
        }
        return rewritten ? Json.write(condition) : conditionJson;
    }

    /** Same scalar/blank rule as ActionConditionMatcher.text. */
    private static boolean isMonitorReferenceValue(JsonNode value) {
        return value != null && !value.isNull() && value.isValueNode()
                && !value.asText().trim().isEmpty();
    }

    // ========== Comparison ==========

    /**
     * Whether two portable renderings describe the same definition. Both sides
     * are always produced by the same renderer, so this is a plain tree
     * comparison once the {@linkplain #EMBEDDED_JSON_FIELDS embedded JSON
     * strings} are parsed — which is what keeps a re-indented hand-edited
     * config from reading as a change and filling the diff with updates that
     * change nothing.
     */
    private static boolean sameDefinition(ObjectNode incoming, ObjectNode existing) {
        return comparable(incoming).equals(comparable(existing));
    }

    /** Copy of a portable node with its embedded JSON strings parsed into trees. */
    private static JsonNode comparable(ObjectNode node) {
        ObjectNode copy = node.deepCopy();
        for (String field : EMBEDDED_JSON_FIELDS) {
            JsonNode value = copy.get(field);
            if (value == null || !value.isTextual()) {
                continue;
            }
            try {
                copy.set(field, Json.mapper().readTree(value.asText()));
            } catch (Exception e) {
                // Not JSON after all: compare it as the raw string it is.
            }
        }
        return copy;
    }

    // ========== Plumbing ==========

    /**
     * Retain every persisted row by id, including legacy names that collide
     * after trimming/case folding. A name lookup is safe only when unique;
     * export and existing chain traversal must never discard the other rows.
     */
    private static final class ActionIndex {

        private final Map<Integer, Action> byId = new LinkedHashMap<>();
        private final Map<String, Action> byName = new HashMap<>();
        private final Set<String> ambiguousNames = new LinkedHashSet<>();

        static ActionIndex of(List<Action> actions) {
            ActionIndex index = new ActionIndex();
            for (Action action : actions) {
                index.put(action);
            }
            return index;
        }

        void put(Action action) {
            byId.put(action.getId(), action);
            String key = nameKey(action.getName());
            Action previous = byName.put(key, action);
            if (previous != null && !previous.getId().equals(action.getId())) {
                ambiguousNames.add(key);
            }
        }

        List<Action> all() {
            return new ArrayList<>(byId.values());
        }

        boolean isAmbiguous(String name) {
            return name != null && ambiguousNames.contains(nameKey(name));
        }

        Action byName(String name) {
            return name == null || isAmbiguous(name) ? null : byName.get(nameKey(name));
        }

        Action byId(Integer id) {
            return id == null ? null : byId.get(id);
        }
    }

    /**
     * Preserve every persisted monitor by id for export. Names may only be
     * resolved when unique, including in the incoming document. Rejected
     * definitions and their dependencies remain unavailable to the later action pass.
     *
     * <p>Kept live through the run — every create feeds back into it — so a
     * monitor created early in a document can be a suppression parent or a
     * condition target later in the same document. Everything it holds is
     * therefore a persisted monitor with a real id, which is what lets the
     * dependency passes resolve a reference straight to the id they have to
     * write.</p>
     */
    private static final class MonitorIndex {

        private final Map<Integer, Monitor> byId = new LinkedHashMap<>();
        private final Map<String, Monitor> byName = new HashMap<>();
        private final Set<String> ambiguousNames = new LinkedHashSet<>();
        private final Map<String, String> rejectedNames = new LinkedHashMap<>();

        static MonitorIndex of(List<Monitor> monitors) {
            MonitorIndex index = new MonitorIndex();
            for (Monitor monitor : monitors) {
                index.put(monitor);
            }
            return index;
        }

        void put(Monitor monitor) {
            byId.put(monitor.getId(), monitor);
            String key = nameKey(monitor.getName());
            Monitor previous = byName.put(key, monitor);
            if (previous != null && !previous.getId().equals(monitor.getId())) {
                ambiguousNames.add(key);
            }
        }

        String unavailableReason(String name) {
            if (name == null) return null;
            String key = nameKey(name);
            if (rejectedNames.containsKey(key)) return rejectedNames.get(key);
            return ambiguousNames.contains(key)
                    ? "matches multiple monitors on this server after trimming and ignoring case"
                    : null;
        }

        /** A destination-only suppression chain must not reuse a rejected document entry. */
        String unavailableReferenceReason(String name) {
            String problem = unavailableReason(name);
            if (problem != null) return problem;
            Set<Integer> visited = new LinkedHashSet<>();
            Monitor monitor = byName(name);
            while (monitor != null && visited.add(monitor.getId())) {
                if (rejectedNames.containsKey(nameKey(monitor.getName()))) {
                    return "depends on monitor '" + monitor.getName() + "' that was rejected during this import";
                }
                monitor = byId(monitor.getSuppressedByMonitorId());
            }
            return null;
        }

        Set<String> unavailableNames() {
            Set<String> names = new LinkedHashSet<>(ambiguousNames);
            names.addAll(rejectedNames.keySet());
            return names;
        }

        boolean rejectName(String name, String reason) {
            String key = nameKey(name);
            if (rejectedNames.containsKey(key)) {
                return false;
            }
            // Record a rejected document entry even when its name was already
            // ambiguous, so destination-only chains cannot reuse its old row.
            String existingProblem = unavailableReason(name);
            rejectedNames.put(key, existingProblem == null ? reason : existingProblem);
            return true;
        }

        List<Monitor> all() {
            return new ArrayList<>(byId.values());
        }

        Monitor byName(String name) {
            return name == null || unavailableReason(name) != null ? null : byName.get(nameKey(name));
        }

        /** The stored or imported monitor with this name, whether or not this import rejected the name. */
        Monitor storedByName(String name) {
            return name == null ? null : byName.get(nameKey(name));
        }

        Monitor byId(Integer id) {
            return id == null ? null : byId.get(id);
        }

        boolean has(String name) {
            return byName(name) != null;
        }

        /**
         * Target id for a name, or {@code null} for a name neither this server
         * nor this run has — every monitor in the index is persisted, so an
         * absent id and an unknown name are the same answer to the caller.
         */
        Integer idOf(String name) {
            Monitor monitor = byName(name);
            return monitor == null ? null : monitor.getId();
        }

        /** Name for an id, or {@code null} for {@code null} and for ids this server does not have. */
        String nameOf(Integer id) {
            Monitor monitor = id == null ? null : byId.get(id);
            return monitor == null ? null : monitor.getName();
        }

        /** Overload for the condition rewriter, which works in strings both ways. */
        String nameOf(String id) {
            try {
                String text = id.trim();
                Integer parsed = Integer.valueOf(text);
                // Runtime compares scalar text, so "01" and "+1" do not
                // reference monitor 1 and must not export as its name.
                return parsed.toString().equals(text) ? nameOf(parsed) : null;
            } catch (NumberFormatException e) {
                return null; // not an id at all — leave the value alone
            }
        }
    }

    /** Match key: trimmed and case-folded, matching the services' duplicate-name check. */
    private static String nameKey(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    /** Reads a text field, treating missing, JSON-null, and non-object parents alike as absent. */
    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node == null || !node.isObject() ? null : node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    /**
     * The most useful message from a failure. Jackson's binding exceptions
     * carry a class-and-line suffix that means nothing to an operator reading
     * a skipped row, and a null message would render as "null" — so the
     * message is trimmed at its first newline and falls back to the exception
     * type.
     */
    private static String rootMessage(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        int newline = message.indexOf('\n');
        return (newline < 0 ? message : message.substring(0, newline)).trim();
    }

    /** Counts entries with one outcome. */
    private static int countOf(List<ImportEntry> entries, String outcome) {
        int count = 0;
        for (ImportEntry entry : entries) {
            if (outcome.equals(entry.getOutcome())) {
                count++;
            }
        }
        return count;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    // ========== Result DTOs ==========

    /**
     * The {@code POST /import} response: a report of what the run actually did
     * to this server, per entity. Totals alone would not do — an entry a
     * validation failure or an unresolved reference left untouched is the one
     * the operator has to go act on, and only its own row can say why.
     */
    public static final class ImportResult {

        private int schemaVersion;
        private String exportedAt;
        private int created;
        private int updated;
        private int skipped;
        private List<ImportEntry> entries = new ArrayList<>();
        private String secretsNotice;

        /**
         * @return the {@code schemaVersion} the document declared, echoed so a
         *         saved result records which format it was read as
         */
        public int getSchemaVersion() {
            return schemaVersion;
        }

        public void setSchemaVersion(int schemaVersion) {
            this.schemaVersion = schemaVersion;
        }

        /**
         * @return the document's {@code exportedAt} verbatim — an echo of what
         *         the file claims, kept as text rather than parsed so a
         *         malformed cosmetic field cannot fail an otherwise valid
         *         import; {@code null} if the document carried none
         */
        public String getExportedAt() {
            return exportedAt;
        }

        public void setExportedAt(String exportedAt) {
            this.exportedAt = exportedAt;
        }

        /** @return how many entities were created */
        public int getCreated() {
            return created;
        }

        public void setCreated(int created) {
            this.created = created;
        }

        /** @return how many entities were updated */
        public int getUpdated() {
            return updated;
        }

        public void setUpdated(int updated) {
            this.updated = updated;
        }

        /**
         * @return how many entities were left untouched — both those already
         *         matching this server and those a failure stopped; each
         *         entry's reason says which
         */
        public int getSkipped() {
            return skipped;
        }

        public void setSkipped(int skipped) {
            this.skipped = skipped;
        }

        /**
         * @return one row per document entity, in the order they were
         *         processed (monitors, then actions, then windows); never
         *         {@code null}
         */
        public List<ImportEntry> getEntries() {
            return entries;
        }

        public void setEntries(List<ImportEntry> entries) {
            this.entries = entries == null ? new ArrayList<>() : entries;
        }

        /**
         * @return a single sentence naming every action still needing a
         *         credential entered here, or {@code null} when none does
         */
        public String getSecretsNotice() {
            return secretsNotice;
        }

        public void setSecretsNotice(String secretsNotice) {
            this.secretsNotice = secretsNotice;
        }
    }

    /** What happened to one entity in the document — one row of the result table. */
    public static final class ImportEntry {

        private final String entityType;
        private final String name;
        private String outcome;
        private String reason;
        private List<String> secretsKept = new ArrayList<>();
        private List<String> secretsRequired = new ArrayList<>();
        private String secretsNote;

        /**
         * @param entityType one of {@link ExportImportService#TYPE_MONITOR},
         *                   {@link ExportImportService#TYPE_ACTION},
         *                   {@link ExportImportService#TYPE_MAINTENANCE_WINDOW}
         * @param name       the entity's name as the document spells it; may be
         *                   {@code null} for an entry that has none, which is
         *                   itself a skip reason
         */
        ImportEntry(String entityType, String name) {
            this.entityType = entityType;
            this.name = name;
        }

        /** Marks this entry created and returns itself, for a one-line call site. */
        ImportEntry created() {
            this.outcome = OUTCOME_CREATED;
            return this;
        }

        /** Marks this entry updated and returns itself. */
        ImportEntry updated() {
            this.outcome = OUTCOME_UPDATED;
            return this;
        }

        /** Marks this entry skipped with the reason it was skipped, and returns itself. */
        ImportEntry skipped(String reason) {
            this.outcome = OUTCOME_SKIPPED;
            this.reason = reason;
            return this;
        }

        /** @return which entity list this row came from */
        public String getEntityType() {
            return entityType;
        }

        /** @return the entity's name — the value the import matched on */
        public String getName() {
            return name;
        }

        /**
         * @return {@link ExportImportService#OUTCOME_CREATED},
         *         {@link ExportImportService#OUTCOME_UPDATED}, or
         *         {@link ExportImportService#OUTCOME_SKIPPED}
         */
        public String getOutcome() {
            return outcome;
        }

        /**
         * @return why this entry was skipped — "already matches this server",
         *         an unresolved reference, or the service's own validation
         *         message; {@code null} for a create or update
         */
        public String getReason() {
            return reason;
        }

        /**
         * @return config fields that arrived as the redaction marker and were
         *         satisfied by the value already stored here — nothing to do;
         *         never {@code null}
         */
        public List<String> getSecretsKept() {
            return secretsKept;
        }

        void setSecretsKept(List<String> secretsKept) {
            this.secretsKept = secretsKept == null ? new ArrayList<>() : secretsKept;
        }

        /**
         * @return config fields that arrived as the redaction marker with no
         *         stored value behind them on this server — these must be
         *         entered here before the action can deliver; never
         *         {@code null}
         */
        public List<String> getSecretsRequired() {
            return secretsRequired;
        }

        void setSecretsRequired(List<String> secretsRequired) {
            this.secretsRequired = secretsRequired == null ? new ArrayList<>() : secretsRequired;
        }

        /**
         * @return the human sentence covering {@link #getSecretsKept()} and
         *         {@link #getSecretsRequired()}, or {@code null} when this
         *         entity carried no secrets at all
         */
        public String getSecretsNote() {
            return secretsNote;
        }

        void setSecretsNote(String secretsNote) {
            this.secretsNote = secretsNote;
        }
    }
}
