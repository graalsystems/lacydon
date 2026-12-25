package graal.systems.system.domain.bundle;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ProjectImportPlan.Field;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/** The JSON of a bundle (ADR 0137): one form for one content, so that two of them can be compared and read in a diff. */
public final class BundleJson {

    /** Free content of the user: an empty value or a null there is a value, and stays. */
    private static final Set<String> FREE = Set.of("definition", "env", "metadata", "parameters", "variables", "conf", "body", "headers", "default");

    private static final List<String> OWN = List.of("name", "type");

    private BundleJson() {
    }

    private static boolean empty(JsonNode node) {
        return node == null || node.isNull() || (node.isArray() || node.isObject()) && node.isEmpty();
    }

    /** Keys in order, empty fields gone (but not inside the free content of the user). */
    public static JsonNode canonical(JsonNode node) {
        return canonical(node, false);
    }

    private static JsonNode canonical(JsonNode node, boolean free) {
        if (node.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            node.properties().forEach(e -> {
                JsonNode value = canonical(e.getValue(), free || FREE.contains(e.getKey()));
                if (free || !empty(value)) {
                    sorted.put(e.getKey(), value);
                }
            });
            ObjectNode out = JsonNodeFactory.instance.objectNode();
            sorted.forEach(out::set);
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = JsonNodeFactory.instance.arrayNode();
            node.forEach(n -> out.add(canonical(n, free)));
            return out;
        }
        return node;
    }

    /** Every string of the tree, keys included, with the name of the field that holds it. */
    public static void strings(JsonNode node, Consumer<String> each) {
        if (node.isString()) {
            each.accept(node.asString());
        } else if (node.isObject()) {
            node.properties().forEach(e -> {
                each.accept(e.getKey());
                strings(e.getValue(), each);
            });
        } else if (node.isArray()) {
            node.forEach(n -> strings(n, each));
        }
    }

    /**
     * The same tree with every string, keys included, rewritten.
     *
     * @param rewrite from the name of the field that holds the string ({@code null} for a key) and the string
     */
    public static JsonNode rewrite(JsonNode node, BiFunction<String, String, String> rewrite) {
        return rewrite(node, null, rewrite);
    }

    private static JsonNode rewrite(JsonNode node, String field, BiFunction<String, String, String> rewrite) {
        if (node.isString()) {
            return JsonNodeFactory.instance.stringNode(rewrite.apply(field, node.asString()));
        }
        if (node.isObject()) {
            ObjectNode out = JsonNodeFactory.instance.objectNode();
            node.properties().forEach(e -> out.set(rewrite.apply(null, e.getKey()), rewrite(e.getValue(), e.getKey(), rewrite)));
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = JsonNodeFactory.instance.arrayNode();
            node.forEach(n -> out.add(rewrite(n, field, rewrite)));
            return out;
        }
        return node;
    }

    /**
     * {@link #rewrite} of a definition: its own name and type (the two top fields) are not content, and stay. A field
     * of that name deeper in it is content like any other.
     */
    public static ObjectNode rewriteBody(JsonNode body, BiFunction<String, String, String> rewrite) {
        ObjectNode content = ((ObjectNode) body).deepCopy();
        content.remove(OWN);
        ObjectNode out = (ObjectNode) rewrite(content, rewrite);
        OWN.stream().filter(body::has).forEach(field -> out.set(field, body.get(field)));
        return out;
    }

    /** {@link #strings} of a definition, without its own name and type. */
    public static void bodyStrings(JsonNode body, Consumer<String> each) {
        ObjectNode content = ((ObjectNode) body).deepCopy();
        content.remove(OWN);
        strings(content, each);
    }

    /** Equal in content: {@code 1} and {@code 1.0} are the same number. */
    public static boolean same(JsonNode a, JsonNode b) {
        return a == null || b == null ? a == b : differences(a, b).isEmpty();
    }

    /** Where two bodies differ, as JSON Pointers. An array is one value: its items have no identity. */
    public static List<Field> differences(JsonNode before, JsonNode after) {
        List<Field> out = new ArrayList<>();
        differences("", before, after, out);
        return out;
    }

    private static void differences(String path, JsonNode before, JsonNode after, List<Field> out) {
        if (before != null && after != null && before.isObject() && after.isObject()) {
            Set<String> keys = new LinkedHashSet<>();
            before.properties().forEach(e -> keys.add(e.getKey()));
            after.properties().forEach(e -> keys.add(e.getKey()));
            keys.stream().sorted().forEach(k -> differences(path + '/' + k.replace("~", "~0").replace("/", "~1"), before.get(k), after.get(k), out));
            return;
        }
        if (!equalValues(before, after)) {
            out.add(new Field(path, before, after));
        }
    }

    private static boolean equalValues(JsonNode a, JsonNode b) {
        if (a == null || b == null) {
            return a == b;
        }
        if (a.isNumber() && b.isNumber()) {
            return a.decimalValue().compareTo(b.decimalValue()) == 0;
        }
        if (a.isArray() && b.isArray()) {
            if (a.size() != b.size()) {
                return false;
            }
            for (int i = 0; i < a.size(); i++) {
                List<Field> inner = new ArrayList<>();
                differences("", a.get(i), b.get(i), inner);
                if (!inner.isEmpty()) {
                    return false;
                }
            }
            return true;
        }
        return a.equals(b);
    }
}
