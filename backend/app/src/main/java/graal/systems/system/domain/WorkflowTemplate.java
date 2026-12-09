// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A template of a workflow step field (ADR 0102) : text with {@code {{ expression }}} placeholders, where the
 * expression is ONE operand of the closed grammar of {@link WorkflowCondition} ({@code steps.x.outputs.k},
 * {@code params.p}, {@code item}, {@code len(…)}…), optionally followed by filters : {@code | json},
 * {@code | default('x')}, {@code | urlencode}. Nothing is executed. Rendering : a string is itself, a number or a
 * boolean their JSON text, an object or a list their JSON, {@code null} the empty string. A template that is exactly
 * one placeholder keeps the typed value ({@link #value}).
 */
public final class WorkflowTemplate {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Placeholders per template. */
    public static final int MAX_PLACEHOLDERS = 64;

    private sealed interface Part permits Text, Placeholder {
    }

    private record Text(String text) implements Part {
    }

    private record Placeholder(WorkflowCondition.Value value, List<Filter> filters) implements Part {
    }

    private record Filter(String name, String argument) {
    }

    private final List<Part> parts;
    private final Set<String> steps;
    private final Set<String> roots;

    private WorkflowTemplate(List<Part> parts, Set<String> steps, Set<String> roots) {
        this.parts = parts;
        this.steps = steps;
        this.roots = roots;
    }

    /** True when the text holds at least one {@code {{}}. */
    public static boolean isTemplate(String text) {
        return text != null && text.contains("{{");
    }

    /** Parses ; {@link IllegalArgumentException} saying what is wrong. */
    public static WorkflowTemplate parse(String text) {
        List<Part> parts = new ArrayList<>();
        Set<String> steps = new LinkedHashSet<>();
        Set<String> roots = new LinkedHashSet<>();
        if (text == null) {
            return new WorkflowTemplate(List.of(), Set.of(), Set.of());
        }
        int i = 0;
        int count = 0;
        while (i < text.length()) {
            int open = text.indexOf("{{", i);
            if (open < 0) {
                parts.add(new Text(text.substring(i)));
                break;
            }
            if (open > i) {
                parts.add(new Text(text.substring(i, open)));
            }
            int close = text.indexOf("}}", open + 2);
            if (close < 0) {
                throw new IllegalArgumentException("« {{ » sans « }} » à la position " + open);
            }
            if (++count > MAX_PLACEHOLDERS) {
                throw new IllegalArgumentException("plus de " + MAX_PLACEHOLDERS + " expressions {{ }}");
            }
            Placeholder placeholder = placeholder(text.substring(open + 2, close));
            steps.addAll(placeholder.value.references());
            roots.addAll(placeholder.value.roots());
            parts.add(placeholder);
            i = close + 2;
        }
        return new WorkflowTemplate(List.copyOf(parts), Collections.unmodifiableSet(steps), Collections.unmodifiableSet(roots));
    }

    private static Placeholder placeholder(String body) {
        List<String> pieces = splitFilters(body);
        WorkflowCondition.Value value = WorkflowCondition.parseValue(pieces.getFirst().strip());
        List<Filter> filters = new ArrayList<>();
        for (String raw : pieces.subList(1, pieces.size())) {
            String filter = raw.strip();
            if (filter.equals("json") || filter.equals("urlencode") || filter.equals("raw")) {
                filters.add(new Filter(filter, null));
            } else if (filter.startsWith("default(") && filter.endsWith(")")) {
                String argument = filter.substring("default(".length(), filter.length() - 1).strip();
                if (argument.length() < 2 || !(argument.startsWith("'") && argument.endsWith("'")
                        || argument.startsWith("\"") && argument.endsWith("\""))) {
                    throw new IllegalArgumentException("default() attend une chaîne entre guillemets");
                }
                filters.add(new Filter("default", argument.substring(1, argument.length() - 1)));
            } else {
                throw new IllegalArgumentException("filtre inconnu « " + filter + " » (json, default('…'), urlencode, raw)");
            }
        }
        return new Placeholder(value, List.copyOf(filters));
    }

    /** Splits on {@code |} outside quotes ({@code ||} is not part of an operand, it is refused by the parser). */
    private static List<String> splitFilters(String body) {
        List<String> pieces = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (quote != 0) {
                current.append(c);
                if (c == '\\' && i + 1 < body.length()) {
                    current.append(body.charAt(++i));
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
                current.append(c);
            } else if (c == '|') {
                pieces.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        pieces.add(current.toString());
        return pieces;
    }

    /** The cited steps (must be ancestors of the step that holds the template). */
    public Set<String> references() {
        return this.steps;
    }

    /** The other roots read ({@code item} only exists in a {@code for_each} step). */
    public Set<String> roots() {
        return this.roots;
    }

    /** Renders as text. */
    public String render(WorkflowCondition.Context context) {
        return render(context, null);
    }

    /**
     * Renders as text, each placeholder's text passed through {@code escape} (a URL path segment, a JSON string…) unless
     * it carries {@code | json}, {@code | urlencode} or {@code | raw} : a value from an upstream step cannot rewrite the
     * request around it.
     */
    public String render(WorkflowCondition.Context context, java.util.function.UnaryOperator<String> escape) {
        StringBuilder out = new StringBuilder();
        for (Part part : this.parts) {
            if (part instanceof Text text) {
                out.append(text.text);
            } else if (part instanceof Placeholder placeholder) {
                String rendered = text(apply(placeholder, context));
                boolean explicit = placeholder.filters.stream().anyMatch(f -> !f.name.equals("default"));
                out.append(escape == null || explicit ? rendered : escape.apply(rendered));
            }
        }
        return out.toString();
    }

    /** A URL path segment : everything but unreserved characters is encoded, {@code /} included. */
    public static String pathSegment(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** The inside of a JSON string (without its quotes). */
    public static String jsonString(String text) {
        String quoted = JSON.writeValueAsString(text);
        return quoted.substring(1, quoted.length() - 1);
    }

    /** The typed value when the template is exactly ONE placeholder (blanks around it ignored), else the text. */
    public Object value(WorkflowCondition.Context context) {
        List<Part> meaningful = this.parts.stream()
                .filter(part -> !(part instanceof Text text) || !text.text.isBlank())
                .toList();
        if (meaningful.size() == 1 && meaningful.getFirst() instanceof Placeholder placeholder) {
            return apply(placeholder, context);
        }
        return render(context);
    }

    private static Object apply(Placeholder placeholder, WorkflowCondition.Context context) {
        Object value = placeholder.value.value(context);
        for (Filter filter : placeholder.filters) {
            value = switch (filter.name) {
                case "json" -> json(value);
                case "urlencode" -> URLEncoder.encode(text(value), StandardCharsets.UTF_8);
                case "raw" -> value;
                default -> value == null || "".equals(value) ? filter.argument : value;
            };
        }
        return value;
    }

    /** The text of a value, as a template writes it. */
    public static String text(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof BigDecimal decimal) {
            return decimal.stripTrailingZeros().scale() <= 0 ? decimal.toBigInteger().toString() : decimal.toPlainString();
        }
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        return json(value);
    }

    static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("valeur non sérialisable en JSON");
        }
    }
}
