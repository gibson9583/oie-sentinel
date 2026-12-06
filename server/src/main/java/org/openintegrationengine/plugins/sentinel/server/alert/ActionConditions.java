/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.alert;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;

import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.shared.model.Action;

/**
 * The rows of an action's condition, read the same way by the dispatcher
 * ({@link ActionConditionMatcher}), the save-time checks
 * ({@link ServerAlertReach}), the import and the monitor-reference cleanup,
 * so no two of them can read a row differently.
 *
 * <p>A field or operator is its scalar text with ASCII whitespace trimmed
 * ({@link String#trim()}), compared with ASCII-only case folding: {@code
 * "in"} is {@code IN} and {@code "monitor_type"} is {@code MONITOR_TYPE},
 * but a spelling that only Unicode case folding would accept (a dotted
 * capital I, a dotless small i, a long s) is an unknown field or operator,
 * which fails its row closed at dispatch. Values are trimmed the same way and
 * compared with {@link #same} wherever a name is meant.</p>
 */
public final class ActionConditions {

    /** A row's field. */
    public enum Field {
        SEVERITY, MONITOR_TYPE, MONITOR, CHANNEL, CHANNEL_GROUP, CHANNEL_TAG, EVENT_TYPE,
        /** Text that names no field this version knows. */
        UNKNOWN,
        /** No field, a blank one, or one that isn't text. */
        MISSING;

        /** A field about channels, which a server alert never matches whatever the operator. */
        public boolean isChannel() {
            return this == CHANNEL || this == CHANNEL_GROUP || this == CHANNEL_TAG;
        }
    }

    /** A row's operator. */
    public enum Operator {
        EQ("="), NE("!="), GE(">="), IN("IN"), UNKNOWN(null), MISSING(null);

        private final String text;

        Operator(String text) {
            this.text = text;
        }
    }

    /** What the condition JSON as a whole is. */
    public enum Shape {
        /** Absent, blank or JSON null: no rows, so the action matches everything its mode covers. */
        NONE,
        /** A JSON array; its elements are the rows (an empty array has none). */
        ROWS,
        /** Not JSON. */
        UNREADABLE,
        /** JSON, but not an array. */
        NOT_ARRAY
    }

    /** One element of the condition array. */
    public record Row(JsonNode node, Field field, String fieldText, Operator operator, String operatorText) {

        /** Whether the element is a JSON object at all; one that isn't fails at dispatch. */
        public boolean isObject() {
            return node != null && node.isObject();
        }

        /** The {@code value} node, or {@code null}. */
        public JsonNode value() {
            return isObject() ? node.get("value") : null;
        }

        /** The single trimmed scalar an {@code =}, {@code !=} or {@code >=} row needs, or {@code null}. */
        public String single() {
            JsonNode value = value();
            return value == null || value.isArray() || value.isObject() ? null : text(value);
        }

        /**
         * The trimmed scalars an {@code IN} row lists: a scalar counts as a
         * one-element list, an array contributes its scalar elements.
         */
        public List<String> values() {
            List<String> result = new ArrayList<>();
            JsonNode value = value();
            if (value == null || value.isNull()) {
                return result;
            }
            if (value.isArray()) {
                for (JsonNode element : value) {
                    String text = text(element);
                    if (text != null) {
                        result.add(text);
                    }
                }
            } else {
                String text = text(value);
                if (text != null) {
                    result.add(text);
                }
            }
            return result;
        }

        /** What an {@code =} or {@code IN} row names: its single value or its list; nothing for other operators. */
        public List<String> named() {
            if (operator == Operator.EQ) {
                String single = single();
                return single == null ? List.of() : List.of(single);
            }
            return operator == Operator.IN ? values() : List.of();
        }
    }

    private final Shape shape;
    private final List<Row> rows;

    private ActionConditions(Shape shape, List<Row> rows) {
        this.shape = shape;
        this.rows = Collections.unmodifiableList(rows);
    }

    /** Reads an action's condition; a {@code null} action has none. */
    public static ActionConditions of(Action action) {
        return of(action != null ? action.getConditionJson() : null);
    }

    /** Reads condition JSON. */
    public static ActionConditions of(String conditionJson) {
        if (conditionJson == null || conditionJson.isBlank()) {
            return new ActionConditions(Shape.NONE, List.of());
        }
        JsonNode root;
        try {
            root = Json.mapper().readTree(conditionJson);
        } catch (Exception unreadable) {
            return new ActionConditions(Shape.UNREADABLE, List.of());
        }
        if (root == null || root.isNull() || root.isMissingNode()) {
            return new ActionConditions(Shape.NONE, List.of());
        }
        if (!root.isArray()) {
            return new ActionConditions(Shape.NOT_ARRAY, List.of());
        }
        List<Row> rows = new ArrayList<>();
        for (JsonNode node : root) {
            rows.add(row(node));
        }
        return new ActionConditions(Shape.ROWS, rows);
    }

    /** Reads one element of a condition array. */
    public static Row row(JsonNode node) {
        if (node == null || !node.isObject()) {
            return new Row(node, Field.MISSING, null, Operator.MISSING, null);
        }
        String fieldText = text(node.get("field"));
        String operatorText = text(node.get("operator"));
        return new Row(node, field(fieldText), fieldText, operator(operatorText), operatorText);
    }

    public Shape shape() {
        return shape;
    }

    public List<Row> rows() {
        return rows;
    }

    /** Whether any row is about channels, whatever its operator or value. */
    public boolean hasChannelRow() {
        for (Row row : rows) {
            if (row.field().isChannel()) {
                return true;
            }
        }
        return false;
    }

    /** ASCII-only case-insensitive equality; {@code false} when either is {@code null}. */
    public static boolean same(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) {
            return false;
        }
        for (int i = 0; i < a.length(); i++) {
            if (asciiUpper(a.charAt(i)) != asciiUpper(b.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** Upper case for ASCII letters only. */
    public static String asciiUpper(String text) {
        StringBuilder upper = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            upper.append(asciiUpper(text.charAt(i)));
        }
        return upper.toString();
    }

    /**
     * Whether the text is how a monitor id is written: the decimal form of a
     * positive int, no sign, no leading zero. A row names a monitor only by
     * that exact text, so {@code "05"} names none.
     */
    public static boolean isMonitorId(String text) {
        if (text == null || text.isEmpty() || text.length() > 10 || text.charAt(0) == '0') {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < '0' || text.charAt(i) > '9') {
                return false;
            }
        }
        return Long.parseLong(text) <= Integer.MAX_VALUE;
    }

    private static char asciiUpper(char c) {
        return c >= 'a' && c <= 'z' ? (char) (c - ('a' - 'A')) : c;
    }

    private static Field field(String text) {
        if (text == null) {
            return Field.MISSING;
        }
        String upper = asciiUpper(text);
        for (Field field : Field.values()) {
            if (field != Field.UNKNOWN && field != Field.MISSING && field.name().equals(upper)) {
                return field;
            }
        }
        return Field.UNKNOWN;
    }

    private static Operator operator(String text) {
        if (text == null) {
            return Operator.MISSING;
        }
        String upper = asciiUpper(text);
        for (Operator operator : Operator.values()) {
            if (operator.text != null && operator.text.equals(upper)) {
                return operator;
            }
        }
        return Operator.UNKNOWN;
    }

    /** A scalar node's text with ASCII whitespace trimmed; {@code null} for containers, JSON null and blanks. */
    public static String text(JsonNode node) {
        if (node == null || node.isNull() || node.isArray() || node.isObject() || node.isMissingNode()) {
            return null;
        }
        String text = node.asText().trim();
        return text.isEmpty() ? null : text;
    }
}
