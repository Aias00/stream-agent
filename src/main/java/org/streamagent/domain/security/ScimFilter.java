package org.streamagent.domain.security;

import com.fasterxml.jackson.databind.*;

import java.time.*;
import java.util.*;

/** Bounded SCIM grammar. SQL identifiers come exclusively from the field table below. */
final class ScimFilter {
    private ScimFilter() {}

    private enum Kind {
        WORD,
        STRING,
        LEFT,
        RIGHT,
        END
    }

    private enum Type {
        TEXT,
        BOOLEAN,
        DATE
    }

    private record Token(Kind kind, String value, int start, int end) {}

    private record Field(
            String column, String equality, Type type, boolean lower, boolean nullable) {}

    static ScimProtocol.Filter parse(String expression, ObjectMapper json) {
        if (expression == null) return fragment("1=1");
        if (expression.length() > 1024) throw invalid();
        if (expression.isBlank()) return fragment("1=1");
        return new Parser(expression, json).parse();
    }

    private static ScimProtocol.Invalid invalid() {
        return new ScimProtocol.Invalid(400, "invalidFilter");
    }

    private static ScimProtocol.Filter fragment(String sql, Object... values) {
        return new ScimProtocol.Filter(sql, List.of(values));
    }

    private static ScimProtocol.Filter negate(ScimProtocol.Filter value) {
        return new ScimProtocol.Filter("NOT (" + value.sql() + ")", value.values());
    }

    private static Field field(String name) {
        name = name.toLowerCase(Locale.ROOT);
        String core = ScimProtocol.USER.toLowerCase(Locale.ROOT) + ":";
        if (name.startsWith(core)) name = name.substring(core.length());
        return switch (name) {
            case "username" -> new Field("a.login_name", "a.login_name", Type.TEXT, true, false);
            case "externalid" ->
                    new Field("u.external_id", "u.external_hash", Type.TEXT, false, true);
            case "id" -> new Field("u.resource_id", "u.resource_id", Type.TEXT, false, false);
            case "active" -> new Field("a.enabled", "a.enabled", Type.BOOLEAN, false, false);
            case "meta.created" ->
                    new Field("u.created_at", "u.created_at", Type.DATE, false, false);
            case "meta.lastmodified" ->
                    new Field("u.updated_at", "u.updated_at", Type.DATE, false, false);
            default -> {
                if (name.equals(ScimProtocol.OIDC.toLowerCase(Locale.ROOT) + ":subject"))
                    yield new Field("b.subject_value", "u.subject_hash", Type.TEXT, false, false);
                throw invalid();
            }
        };
    }

    private static ScimProtocol.Filter compare(Field field, String op, JsonNode value) {
        String column = field.column();
        if (op.equals("pr"))
            return fragment(
                    field.type() == Type.TEXT
                            ? "(" + column + " IS NOT NULL AND CHAR_LENGTH(" + column + ")>0)"
                            : column + " IS NOT NULL");
        if (value == null) throw invalid();
        if (value.isNull()) {
            if (!Set.of("eq", "ne").contains(op)) throw invalid();
            return fragment(column + (op.equals("eq") ? " IS NULL" : " IS NOT NULL"));
        }
        if (field.type() == Type.BOOLEAN) {
            if (!value.isBoolean() || !Set.of("eq", "ne").contains(op)) throw invalid();
            return fragment(
                    column + (op.equals("eq") ? "=?" : "<>?"), value.booleanValue() ? 1 : 0);
        }
        if (!value.isTextual()
                || value.textValue().length() > 255
                || !java.nio.charset.StandardCharsets.UTF_8
                        .newEncoder()
                        .canEncode(value.textValue())) throw invalid();
        String text = value.textValue();
        if (field.type() == Type.DATE) return date(column, op, text);
        if (field.lower()) text = text.toLowerCase(Locale.ROOT);
        String sql;
        Object[] args;
        switch (op) {
            case "eq", "ne" -> {
                if (!field.equality().equals(column)) {
                    sql = field.equality() + "=?";
                    args = new Object[] {UserLogins.hash(text)};
                } else {
                    sql = "(" + column + "=? AND CHAR_LENGTH(" + column + ")=CHAR_LENGTH(?))";
                    args = new Object[] {text, text};
                }
            }
            case "co" -> {
                sql = "LOCATE(?," + column + ")>0";
                args = new Object[] {text};
            }
            case "sw" -> {
                sql = "LOCATE(?," + column + ")=1";
                args = new Object[] {text};
            }
            case "ew" -> {
                sql = "LOCATE(?,RIGHT(" + column + ",CHAR_LENGTH(?)))=1";
                args = new Object[] {text, text};
            }
            default -> throw invalid();
        }
        // Every leaf has a two-valued result: NOT must include an unassigned attribute.
        if (field.nullable()) sql = "(" + field.column() + " IS NOT NULL AND " + sql + ")";
        var result = fragment(sql, args);
        return op.equals("ne") ? negate(result) : result;
    }

    private static ScimProtocol.Filter date(String column, String op, String text) {
        if (!Set.of("eq", "ne", "gt", "ge", "lt", "le").contains(op)
                || !text.matches(
                        "[0-9]{4}-[0-9]{2}-[0-9]{2}[Tt][0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?([Zz]|[+-][0-9]{2}:[0-9]{2})"))
            throw invalid();
        try {
            var instant = OffsetDateTime.parse(text.toUpperCase(Locale.ROOT)).toInstant();
            long millis = instant.toEpochMilli();
            boolean fraction = instant.getNano() % 1_000_000 != 0;
            if (fraction && (op.equals("eq") || op.equals("ne")))
                return fragment(op.equals("eq") ? "1=0" : "1=1");
            String operator =
                    switch (op) {
                        case "eq" -> "=";
                        case "ne" -> "<>";
                        case "gt" -> ">";
                        case "ge" -> fraction ? ">" : ">=";
                        case "lt" -> fraction ? "<=" : "<";
                        default -> "<=";
                    };
            return fragment(column + operator + "?", millis);
        } catch (DateTimeException | ArithmeticException failure) {
            throw invalid();
        }
    }

    private static final class Parser {
        private final ObjectMapper json;
        private final List<Token> tokens = new ArrayList<>();
        private int next, predicates;

        Parser(String input, ObjectMapper json) {
            this.json = json;
            int i = 0;
            while (i < input.length()) {
                char c = input.charAt(i);
                if (Character.isWhitespace(c)) {
                    i++;
                    continue;
                }
                int start = i;
                if (c == '(' || c == ')') {
                    tokens.add(new Token(c == '(' ? Kind.LEFT : Kind.RIGHT, "", i, ++i));
                } else if (c == '"') {
                    i++;
                    boolean closed = false;
                    while (i < input.length()) {
                        char ch = input.charAt(i++);
                        if (ch == '\\') {
                            if (i >= input.length()) throw invalid();
                            i++;
                        } else if (ch == '"') {
                            closed = true;
                            break;
                        }
                    }
                    if (!closed) throw invalid();
                    try {
                        var value = json.readTree(input.substring(start, i));
                        if (value == null || !value.isTextual()) throw invalid();
                        tokens.add(new Token(Kind.STRING, value.textValue(), start, i));
                    } catch (java.io.IOException failure) {
                        throw invalid();
                    }
                } else {
                    while (i < input.length()) {
                        char ch = input.charAt(i);
                        if (ch > 127
                                || !(Character.isLetterOrDigit(ch)
                                        || ch == '_'
                                        || ch == '-'
                                        || ch == '.'
                                        || ch == ':')) break;
                        i++;
                    }
                    if (i == start || i - start > 255) throw invalid();
                    tokens.add(new Token(Kind.WORD, input.substring(start, i), start, i));
                }
                if (tokens.size() > 256) throw invalid();
            }
            tokens.add(new Token(Kind.END, "", input.length(), input.length()));
        }

        ScimProtocol.Filter parse() {
            var result = or(0);
            if (peek().kind() != Kind.END) throw invalid();
            return result;
        }

        private Token peek() {
            return tokens.get(next);
        }

        private Token take(Kind kind) {
            var value = peek();
            if (value.kind() != kind) throw invalid();
            next++;
            return value;
        }

        private boolean word(String value) {
            return peek().kind() == Kind.WORD && peek().value().equalsIgnoreCase(value);
        }

        private void gap(Token before, Token after) {
            if (before.end() >= after.start()) throw invalid();
        }

        private ScimProtocol.Filter or(int depth) {
            var result = and(depth);
            while (word("or")) result = combine(result, "OR", depth);
            return result;
        }

        private ScimProtocol.Filter and(int depth) {
            var result = unary(depth);
            while (word("and")) result = combine(result, "AND", depth);
            return result;
        }

        private ScimProtocol.Filter combine(ScimProtocol.Filter left, String op, int depth) {
            var before = tokens.get(next - 1);
            var operator = take(Kind.WORD);
            gap(before, operator);
            gap(operator, peek());
            var right = op.equals("OR") ? and(depth) : unary(depth);
            var values = new ArrayList<>(left.values());
            values.addAll(right.values());
            return new ScimProtocol.Filter(
                    "(" + left.sql() + ") " + op + " (" + right.sql() + ")", values);
        }

        private ScimProtocol.Filter unary(int depth) {
            boolean not = word("not");
            if (not) next++;
            if (peek().kind() == Kind.LEFT) {
                if (depth >= 16) throw invalid();
                next++;
                var result = or(depth + 1);
                take(Kind.RIGHT);
                return not ? negate(result) : result;
            }
            if (not) throw invalid();
            return predicate();
        }

        private ScimProtocol.Filter predicate() {
            if (++predicates > 32) throw invalid();
            var attribute = take(Kind.WORD);
            var operator = take(Kind.WORD);
            gap(attribute, operator);
            String op = operator.value().toLowerCase(Locale.ROOT);
            var selected = field(attribute.value());
            if (op.equals("pr")) return compare(selected, op, null);
            if (!Set.of("eq", "ne", "co", "sw", "ew", "gt", "ge", "lt", "le").contains(op))
                throw invalid();
            var literal = peek();
            gap(operator, literal);
            JsonNode value;
            if (literal.kind() == Kind.STRING) {
                next++;
                value = json.getNodeFactory().textNode(literal.value());
            } else {
                take(Kind.WORD);
                value =
                        switch (literal.value()) {
                            case "true" -> json.getNodeFactory().booleanNode(true);
                            case "false" -> json.getNodeFactory().booleanNode(false);
                            case "null" -> json.getNodeFactory().nullNode();
                            default -> throw invalid();
                        };
            }
            return compare(selected, op, value);
        }
    }
}
