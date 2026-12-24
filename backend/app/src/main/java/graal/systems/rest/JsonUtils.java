package graal.systems.rest;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.github.fge.jsonpatch.JsonPatch;
import com.github.fge.jsonpatch.JsonPatchException;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;

/**
 * The single boundary between the backend's two Jacksons.
 *
 * <p>The REST contract exposes JSON Patch (RFC 6902), implemented by
 * {@code com.github.java-json-tools:json-patch}. This library has been frozen since 2020 and
 * only exists for Jackson&nbsp;2: {@link JsonPatch#fromJson} and {@link JsonPatch#apply}
 * take and return {@code com.fasterxml.jackson.databind.JsonNode}. All the rest of the
 * backend has moved to Jackson&nbsp;3 ({@code tools.jackson.*}), and Spring Boot&nbsp;4 deliberately
 * publishes both BOMs ({@code jackson-2-bom} and {@code jackson-bom}) to allow this
 * cohabitation.</p>
 *
 * <p>This class is the ONLY place in the backend where a Jackson&nbsp;2 type is named. The REST
 * handlers only handle Jackson&nbsp;3 ({@code tools.jackson.databind.JsonNode}, the
 * application {@code ObjectMapper}) and the opaque value {@link JsonPatch}.</p>
 *
 * <h2>How the crossing is done</h2>
 * <p>The two libraries share no type: {@code tools.jackson.databind.JsonNode} and
 * {@code com.fasterxml.jackson.databind.JsonNode} have neither a common ancestor nor interface. The only
 * possible bridge is therefore <strong>JSON text</strong>: we serialize the tree on one side, and
 * re-read it on the other.</p>
 *
 * <h2>Fidelity of the bridge: what was measured</h2>
 * <ul>
 *   <li><strong>Decimals</strong>: the two settings of the bridge mapper are indispensable.
 *       Without {@link DeserializationFeature#USE_BIG_DECIMAL_FOR_FLOATS}, {@code 10.00} is re-read as a
 *       {@code double} and comes out {@code 10.0} (scale lost). With it, but without disabling
 *       {@link JsonNodeFeature#STRIP_TRAILING_BIGDECIMAL_ZEROES}, the Jackson 2 node factory
 *       applies {@code stripTrailingZeros()} and {@code 10.00} comes out {@code 1E+1}. With both,
 *       {@code 10.00} stays {@code 10.00}, identical to what Jackson 3 alone produces. This matters
 *       for the amounts of {@code billing} (Invoice, Price, PaymentMethod).
 *       Note: the original code, entirely Jackson 2, produced {@code 1E+1} — this bridge is
 *       therefore more faithful than it, and aligned with Jackson 3.
 *       These two settings only suffice, however, for the values of the target entity: those
 *       carried by the patch document are deserialized separately, hence the choice made in
 *       {@link #toJsonPatch}.</li>
 *   <li><strong>Integers</strong>: a {@code long} field with a small value comes back as an
 *       {@code IntNode} (re-read from text), where {@code convertValue} produced a
 *       {@code LongNode}. No effect on {@code add} / {@code remove} / {@code replace} / {@code move}
 *       / {@code copy}. However the {@code test} operation compares integers with
 *       {@code JsonNode.equals()} (via {@code JsonNumEquals}), and {@code IntNode(5)} is not equal to
 *       {@code LongNode(5)}: a {@code test} on a {@code long} field with a small value failed
 *       before and succeeds now. This is the behavior expected by RFC 6902, but it is a
 *       change.</li>
 *   <li><strong>Non-numbers</strong>: {@code NaN} and infinities are written in quotes by
 *       default and therefore come back as strings, where {@code convertValue} kept a
 *       {@code DoubleNode}. No domain entity produces any today.</li>
 *   <li><strong>Key order, escapes, non-ASCII characters</strong>: preserved — both
 *       libraries store objects in a {@code LinkedHashMap} and the escaping is
 *       symmetrical.</li>
 *   <li><strong>Cost</strong>: two extra text serializations per {@code PATCH} request,
 *       proportional to the size of the entity.</li>
 * </ul>
 */
@Slf4j
public abstract class JsonUtils {

    /**
     * Jackson 2 mapper reserved to the bridge: it only serves to read and write trees, never to
     * (de)serialize a domain entity. It therefore needs no application configuration.
     */
    private static final com.fasterxml.jackson.databind.ObjectMapper JACKSON_2_BRIDGE =
            com.fasterxml.jackson.databind.json.JsonMapper.builder()
                    // Without this, 10.00 is re-read as a double then rewritten 10.0: the billing
                    // amounts would lose their scale.
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    // Without this, the Jackson 2 node factory applies stripTrailingZeros()
                    // and 10.00 becomes 1E+1. Jackson 3 no longer has this behavior: it must be
                    // disabled explicitly on the Jackson 2 side so that the round trip is neutral.
                    .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
                    .build();

    /**
     * Jackson 3 mapper reserved to the bridge: it only serves to write as text the tree of the request
     * body already decoded by the WebFlux codec.
     */
    private static final ObjectMapper JACKSON_3_BRIDGE = JsonMapper.builder().build();

    /**
     * Converts the body of a {@code PATCH} request (Jackson 3 tree) into a {@link JsonPatch}.
     *
     * <p>The document is deserialized with {@link #JACKSON_2_BRIDGE} rather than with
     * {@code JsonPatch.fromJson(...)}. This is not a detail: {@code fromJson} delegates to a
     * static {@code ObjectReader} of {@code jackson-coreutils}, built on
     * {@code JsonNodeFactory.instance} — hence with {@code stripTrailingZeros()} active. A value
     * {@code 19.90} carried by the patch itself would be reduced to {@code 19.9} <em>before</em>
     * reaching the entity, and our two settings of {@link #JACKSON_2_BRIDGE} could do nothing about it:
     * they only govern the tree of the target entity. By going through our own mapper, the
     * values injected by the patch are protected like those of the entity.</p>
     *
     * <p>{@code JsonPatch} is directly deserializable: its constructor carries
     * {@code @JsonCreator} and {@code JsonPatchOperation} declares its six subtypes via
     * {@code @JsonTypeInfo(property = "op")}. The six operations have been checked.</p>
     *
     * @param patchDocument the JSON Patch document as decoded by WebFlux
     * @return the RFC 6902 patch ready to be applied by {@link #applyPatch}
     */
    /**
     * A WRITE-ONLY field (a secret value) is not in the document that
     * {@link #applyPatch} serializes: a {@code replace} fails on it ("no such path"), and the value could therefore
     * never be replaced by a PATCH (2026-10-05, rotation of a secret from the console). Separates from the
     * patch the {@code add} / {@code replace} operations on {@code /<field>}: {@code value} carries the
     * last requested value (empty if none), {@code others} the rest of the patch, and {@code removed} says whether
     * the patch attempts to remove the field (to be refused by the caller).
     */
    public record WriteOnlyPatch(tools.jackson.databind.JsonNode others, java.util.Optional<String> value, boolean removed) {
    }

    public static WriteOnlyPatch splitWriteOnly(tools.jackson.databind.JsonNode patchDocument, String field) {
        if (patchDocument == null || !patchDocument.isArray()) {
            return new WriteOnlyPatch(patchDocument, java.util.Optional.empty(), false);
        }
        String path = "/" + field;
        tools.jackson.databind.node.ArrayNode others = tools.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        java.util.Optional<String> value = java.util.Optional.empty();
        boolean removed = false;
        for (tools.jackson.databind.JsonNode op : patchDocument) {
            String operation = op.path("op").asString("");
            if (path.equals(op.path("path").asString(""))) {
                if (("add".equals(operation) || "replace".equals(operation)) && op.has("value") && op.get("value").isString()) {
                    value = java.util.Optional.of(op.get("value").asString());
                    continue;
                }
                if ("remove".equals(operation)) {
                    removed = true;
                    continue;
                }
            }
            others.add(op);
        }
        return new WriteOnlyPatch(others, value, removed);
    }

    public static JsonPatch toJsonPatch(JsonNode patchDocument) {
        if (patchDocument == null) {
            // Same contract as JsonPatch.fromJson, which refuses null with a NullPointerException.
            throw new NullPointerException("the JSON Patch document is missing");
        }
        try {
            return JACKSON_2_BRIDGE.readValue(JACKSON_3_BRIDGE.writeValueAsString(patchDocument), JsonPatch.class);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Applies an RFC 6902 patch to an entity and returns the patched entity.
     *
     * <p>Replaces, in each handler, the triplet
     * {@code convertValue} / {@code patch.apply} / {@code treeToValue}. The (de)serialization of
     * the entity is still done by the application {@code ObjectMapper} passed as a parameter, so as
     * to keep exactly the service's configuration (naming strategy, inclusion, date
     * formats). Only the tree&nbsp;↔&nbsp;tree crossing goes through the bridge mapper.</p>
     *
     * <p>The exceptions are the same as before: an invalid patch propagates as is as a
     * {@link JsonPatchException}, without wrapping.</p>
     *
     * @param objectMapper the service's Jackson 3 {@code ObjectMapper}
     * @param patch        the patch to apply
     * @param target        the entity to patch
     * @param type         the class of the entity, for re-reading
     * @return the patched entity
     */
    @SneakyThrows
    public static <T> T applyPatch(ObjectMapper objectMapper, JsonPatch patch, T targetRef, Class<T> type) {
        // Entity -> text, with the application mapper (Jackson 3).
        com.fasterxml.jackson.databind.JsonNode beforeValue = JACKSON_2_BRIDGE.readTree(objectMapper.writeValueAsString(targetRef));
        com.fasterxml.jackson.databind.JsonNode after;
        try {
            com.fasterxml.jackson.databind.JsonNode visible =
                    JACKSON_2_BRIDGE.readTree(objectMapper.writerWithView(graal.systems.core.Views.Public.class).writeValueAsString(targetRef));
            refuseHiddenReads(patch, beforeValue, visible);
            HiddenValues hidden = new HiddenValues();
            after = hidden.restore(patch.apply(hidden.mask(beforeValue, visible, "")), "");
        } catch (JsonPatchException e) {
            // Replaces the trace of the removed ReplaceOperation fork: we name the entity and the
            // cause, without copying the document or the value of the patch (Secret, Identity,
            // PaymentMethod go through here).
            log.debug("Failed to apply the JSON Patch on {}: {}", type.getSimpleName(), e.getMessage());
            throw e;
        }
        after = keepDesignation(beforeValue, after);
        // Text -> entity, with the application mapper (Jackson 3).
        return objectMapper.readValue(JACKSON_2_BRIDGE.writeValueAsString(after), type);
    }

    /**
     * A patch only READS what the public view shows (audit of 2026-10-25, follow-up to ADR 0088). The patched
     * document is the WHOLE entity, {@code @JsonView(Views.Internal.class)} fields included: a {@code copy} of the
     * {@code secret} of an identity or of a device target to {@code /description} returned it in the
     * response, {@code test} made it an oracle, {@code move} moved it. Any operation whose source
     * ({@code from} of a {@code copy} / {@code move}, {@code path} of a {@code test}) is not identical in
     * the public view is refused (400 {@code INVALID_PATCH}) — the root and the ancestors of a hidden field
     * included. Writes ({@code add}, {@code replace}, {@code remove}) read nothing: unchanged.
     *
     * <p>This check gives a readable refusal for the direct cases; the guarantee comes from {@link HiddenValues},
     * which does not depend on reading the pointers (review of 2026-10-25: {@code /items/+1} or an index shifted
     * by a prior {@code add} passed a check done only once on the starting document).</p>
     */
    static void refuseHiddenReads(JsonPatch patch, com.fasterxml.jackson.databind.JsonNode beforeValue,
                                  com.fasterxml.jackson.databind.JsonNode visible) throws JsonPatchException {
        for (com.fasterxml.jackson.databind.JsonNode operation : JACKSON_2_BRIDGE.<com.fasterxml.jackson.databind.JsonNode>valueToTree(patch)) {
            String op = operation.path("op").asText("");
            String source = switch (op) {
                case "copy", "move" -> operation.path("from").asText(null);
                case "test" -> operation.path("path").asText(null);
                default -> null;
            };
            if (source == null) {
                continue;
            }
            com.fasterxml.jackson.core.JsonPointer pointer = com.fasterxml.jackson.core.JsonPointer.compile(source);
            com.fasterxml.jackson.databind.JsonNode read = beforeValue.at(pointer);
            if (!read.isMissingNode() && !read.equals(visible.at(pointer))) {
                throw new JsonPatchException(op + " reads " + (source.isEmpty() ? "/" : source) + ", which is not readable");
            }
        }
    }

    /**
     * The patch is applied to a document in which each value that the public view does not show is replaced by a
     * unique sentinel (the model of {@code KubeconfigPatchGuard}). After the patch, each sentinel must be
     * in ITS place and only once: it takes its value back there. Elsewhere or duplicated, an operation read it
     * ({@code copy}, {@code move}): refusal. Absent, a write replaced it: the new value stays. A
     * {@code test} only ever compares against the sentinel.
     */
    static final class HiddenValues {

        private final String prefix = "hidden-" + java.util.UUID.randomUUID() + "-";
        private final java.util.Map<String, com.fasterxml.jackson.databind.JsonNode> originals = new java.util.HashMap<>();
        private final java.util.Map<String, String> places = new java.util.HashMap<>();
        private final java.util.Set<String> restored = new java.util.HashSet<>();

        com.fasterxml.jackson.databind.JsonNode mask(com.fasterxml.jackson.databind.JsonNode full,
                                                    com.fasterxml.jackson.databind.JsonNode visible, String pointer) {
            if (full.isObject()) {
                com.fasterxml.jackson.databind.node.ObjectNode masked = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
                for (java.util.Map.Entry<String, com.fasterxml.jackson.databind.JsonNode> field : full.properties()) {
                    com.fasterxml.jackson.databind.JsonNode seen = visible != null && visible.isObject() ? visible.get(field.getKey()) : null;
                    masked.set(field.getKey(), mask(field.getValue(), seen, pointer + "/" + escape(field.getKey())));
                }
                return masked;
            }
            if (full.isArray()) {
                boolean same = visible != null && visible.isArray() && visible.size() == full.size();
                com.fasterxml.jackson.databind.node.ArrayNode masked = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
                for (int i = 0; i < full.size(); i++) {
                    masked.add(mask(full.get(i), same ? visible.get(i) : null, pointer + "/" + i));
                }
                return masked;
            }
            if (full.isNull() || full.equals(visible)) {
                return full;
            }
            String sentinel = this.prefix + this.originals.size();
            this.originals.put(sentinel, full);
            this.places.put(sentinel, pointer);
            return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.textNode(sentinel);
        }

        com.fasterxml.jackson.databind.JsonNode restore(com.fasterxml.jackson.databind.JsonNode node, String pointer) throws JsonPatchException {
            if (node instanceof com.fasterxml.jackson.databind.node.ObjectNode object) {
                for (java.util.Map.Entry<String, com.fasterxml.jackson.databind.JsonNode> field : object.properties()) {
                    field.setValue(restore(field.getValue(), pointer + "/" + escape(field.getKey())));
                }
                return object;
            }
            if (node instanceof com.fasterxml.jackson.databind.node.ArrayNode array) {
                for (int i = 0; i < array.size(); i++) {
                    array.set(i, restore(array.get(i), pointer + "/" + i));
                }
                return array;
            }
            if (node.isTextual() && node.asText().contains(this.prefix)) {
                String sentinel = node.asText();
                if (!pointer.equals(this.places.get(sentinel)) || !this.restored.add(sentinel)) {
                    throw new JsonPatchException("the patch reads a value which is not readable");
                }
                return this.originals.get(sentinel);
            }
            return node;
        }

        private static String escape(String name) {
            return name.replace("~", "~0").replace("/", "~1");
        }
    }

    /**
     * The fields that DESIGNATE the resource: its id, its attachments, its creation. Audit of
     * 2026-10-02 (lot A): managers check the permission on the object READ (the id of the URL), then
     * write the PATCHED object — a {@code replace /id} rewrote ANOTHER resource (observed for
     * secrets, bridges, groups; 24 managers out of 31 did not put the id back), and a
     * {@code replace /project_id} moved a job into a project where nobody had checked the permission.
     * They are never changed by a PATCH: the previous value is put back, an absent field is not added.
     */
    static final java.util.Set<String> DESIGNATION = java.util.Set.of(
            "id", "created",
            "tenant_id", "tenantId", "project_id", "projectId", "job_id", "jobId",
            "workflow_id", "workflowId", "experiment_id", "experimentId", "run_id", "runId",
            "layer_id", "layerId", "database_id", "databaseId", "table_id", "tableId",
            "runtime_id", "runtimeId", "model_id", "modelId",
            // The link to the identity provider account (the `sub` of the tokens, debt 15):
            // `PATCH /users/{id}` is allowed to the user on themselves WITHOUT a permission, and it rewrote
            // this link — a local account attached to someone else's Keycloak account.
            "remote_user_id", "remoteUserId",
            // The Keycloak client of an identity (review of 2026-10-25): rewritten, secret rotation and
            // deletion targeted the client of ANOTHER identity of the realm.
            "remote_identity_id", "remoteIdentityId");

    static com.fasterxml.jackson.databind.JsonNode keepDesignation(com.fasterxml.jackson.databind.JsonNode beforeValue,
                                                                  com.fasterxml.jackson.databind.JsonNode after) {
        if (!(after instanceof com.fasterxml.jackson.databind.node.ObjectNode patched) || !beforeValue.isObject()) {
            return after;
        }
        for (String field : DESIGNATION) {
            if (beforeValue.has(field)) {
                patched.set(field, beforeValue.get(field));
            } else {
                patched.remove(field);
            }
        }
        return patched;
    }
}
