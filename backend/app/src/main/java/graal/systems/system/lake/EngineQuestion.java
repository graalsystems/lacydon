package graal.systems.system.lake;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.JsonNode;

/**
 * One question of the SQL engine, as its OPA access control writes it (ADR 0133). The body is
 * {@code {"input": {"context": {...}, "action": {...}}}}.
 *
 * @param user            the session user the engine asks about
 * @param queryId         the query; {@code null} for an impersonation, asked before there is one
 * @param operation       what the user wants to do
 * @param resource        on what, for one decision
 * @param filterResources on what, for the decisions taken in a batch
 */
record EngineQuestion(String user, String queryId, String operation, JsonNode resource, JsonNode filterResources) {

    /** The property of {@code opa.context-file} that carries the key. */
    static final String KEY_PROPERTY = "graal.key";

    /** The body is JSON, and not a question of the engine. */
    static final class Malformed extends RuntimeException {
        Malformed() {
            super("not a question of the engine", null, false, false);
        }
    }

    /** The content of the file the engine was given ({@code opa.context-file}): what proves it. {@code null} without one. */
    static String keyOf(JsonNode body) {
        return text(body.path("input").path("context").path("properties").path(KEY_PROPERTY));
    }

    static EngineQuestion parse(JsonNode body) {
        JsonNode input = body.path("input");
        JsonNode context = input.path("context");
        JsonNode action = input.path("action");
        String user = text(context.path("identity").path("user"));
        String operation = text(action.path("operation"));
        if (user == null || operation == null) {
            throw new Malformed();
        }
        return new EngineQuestion(user, text(context.path("queryId")), operation, action.path("resource"), action.path("filterResources"));
    }

    /** A non-blank string, or {@code null}: a number or an object is not a name. */
    static String text(JsonNode node) {
        return node.isString() && !node.stringValue().isBlank() ? node.stringValue() : null;
    }
}
