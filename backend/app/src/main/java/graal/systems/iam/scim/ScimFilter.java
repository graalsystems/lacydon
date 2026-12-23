package graal.systems.iam.scim;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.ScimException;

import java.util.Locale;

/**
 * The {@code filter} of a SCIM list (RFC 7644 §3.4.2.2), reduced to what Microsoft Entra sends: ONE comparison
 * {@code <attribute> eq <value>}, the value being a JSON string (or {@code true}/{@code false}). The attribute
 * may
 * carry a multi-value sub-filter ({@code emails[type eq "work"].value}) and the prefix of its schema. Any
 * other filter: 400 {@code invalidFilter}, never a wrong result.
 *
 * @param attribute the attribute, without schema prefix or case ({@code username}, {@code externalid},
 *                  {@code emails[type eq "work"].value} becomes {@code emails.value})
 * @param value     the compared value
 */
public record ScimFilter(String attribute, String value) {

    static final String CORE_USER = "urn:ietf:params:scim:schemas:core:2.0:user:";
    static final String CORE_GROUP = "urn:ietf:params:scim:schemas:core:2.0:group:";

    /** The filter, or {@code null} without a filter. */
    public static ScimFilter parse(String filter) {
        if (filter == null || filter.isBlank()) {
            return null;
        }
        String text = filter.trim();
        int i = 0;
        int depth = 0;
        StringBuilder path = new StringBuilder();
        // The attribute path: up to the first blank OUTSIDE a bracketed sub-filter.
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '[') {
                depth++;
            } else if (c == ']') {
                depth--;
            } else if (Character.isWhitespace(c) && depth == 0) {
                break;
            }
            path.append(c);
            i++;
        }
        String rest = text.substring(i).trim();
        int space = rest.indexOf(' ');
        if (depth != 0 || path.isEmpty() || space < 0) {
            throw ScimException.invalidFilter("Unsupported filter: only <attribute> eq \"value\" is supported");
        }
        String operator = rest.substring(0, space).toLowerCase(Locale.ROOT);
        String literal = rest.substring(space + 1).trim();
        if (!"eq".equals(operator)) {
            throw ScimException.invalidFilter("Unsupported operator " + operator + ": only eq is supported");
        }
        return new ScimFilter(normalize(path.toString()), literal(literal));
    }

    /** {@code emails[type eq "work"].value} → {@code emails.value}; schema prefix removed; lower case. */
    static String normalize(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.startsWith(CORE_USER)) {
            lower = lower.substring(CORE_USER.length());
        } else if (lower.startsWith(CORE_GROUP)) {
            lower = lower.substring(CORE_GROUP.length());
        }
        return lower.replaceAll("\\[[^]]*]", "");
    }

    /** A JSON string between quotes (escapes included), or {@code true}/{@code false}. */
    static String literal(String text) {
        if ("true".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text)) {
            return text.toLowerCase(Locale.ROOT);
        }
        if (text.length() < 2 || text.charAt(0) != '"' || text.charAt(text.length() - 1) != '"') {
            throw ScimException.invalidFilter("The value of a filter must be a quoted string");
        }
        StringBuilder value = new StringBuilder();
        for (int i = 1; i < text.length() - 1; i++) {
            char c = text.charAt(i);
            if (c == '"') {
                // An unescaped quote before the end: a second expression (and, or…), not supported.
                throw ScimException.invalidFilter("Unsupported filter: only one comparison is supported");
            }
            if (c == '\\' && i + 1 < text.length() - 1) {
                char next = text.charAt(++i);
                switch (next) {
                    case 'n' -> value.append('\n');
                    case 't' -> value.append('\t');
                    case 'r' -> value.append('\r');
                    case 'b' -> value.append('\b');
                    case 'f' -> value.append('\f');
                    case 'u' -> {
                        if (i + 4 >= text.length()) {
                            throw ScimException.invalidFilter("Invalid escape in the value of the filter");
                        }
                        try {
                            value.append((char) Integer.parseInt(text.substring(i + 1, i + 5), 16));
                        } catch (NumberFormatException e) {
                            throw ScimException.invalidFilter("Invalid escape in the value of the filter");
                        }
                        i += 4;
                    }
                    default -> value.append(next);
                }
            } else {
                value.append(c);
            }
        }
        return value.toString();
    }
}
