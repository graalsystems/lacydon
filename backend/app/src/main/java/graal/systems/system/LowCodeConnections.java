package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The connections a low-code DAG CITES (ADR 0120 §4): a {@code neo4j}, {@code milvus}, {@code qdrant} or
 * {@code opensearch} connector only carries {@code options.connection} = the UUID of a project connection;
 * graal-api
 * BINDS it to the run (implicit binding, ADR 0109) and sets {@code <P>_BASE_URL}, {@code _HOST}, {@code _PORT},
 * {@code _USER}, {@code _PASSWORD}, {@code _SSLROOTCERT}, with {@code <P>} = {@link #prefix}. Stateless, without
 * reading: the shape only; permissions and connection are decided at launch ({@code
 * scheduler.k8s.ConnectionBindings}).
 */
public final class LowCodeConnections {

    public static final String PREFIX = "LOWCODE_CONN_";
    /** The low-code connector types that cite a managed store connection. */
    public static final List<String> TYPES = List.of(DataConnection.NEO4J, DataConnection.MILVUS, DataConnection.QDRANT, DataConnection.OPENSEARCH);
    /** Like the engine's {@code codegen.CONNECTION_ID_PATTERN}. */
    static final Pattern UUID = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    /** A cited connection: its id (lowercase), the connector type, and whether a {@code write} task writes it. */
    public record Reference(String connectionId, String type, boolean write) {
    }

    private LowCodeConnections() {
    }

    /**
     * {@code LOWCODE_CONN_<UPPERCASE UUID WITHOUT HYPHENS>} — 45 characters, within {@code
     * ^[A-Z][A-Z0-9_]{0,47}$}. The
     * SAME function as the engine's {@code codegen.connection_env_prefix} (parity:
     * {@code 00000000-0000-4000-8000-00000000abcd} → {@code LOWCODE_CONN_0000000000004000800000000000ABCD}).
     */
    public static String prefix(String connectionId) {
        if (connectionId == null || !UUID.matcher(connectionId).matches()) {
            throw StandardErrorCodes.JOB_INVALID.wrapAsException("a low-code connector cites a connection by its UUID, not " + connectionId);
        }
        return PREFIX + connectionId.replace("-", "").toUpperCase(Locale.ROOT);
    }

    /**
     * The connections cited by the DAG's store connectors ({@code tasks.*.params.connector}), in order, once
     * each; a connection read AND written is {@code write}. A connector without {@code connection} is ignored here
     * (the engine has already refused it with 422); two different types for the same connection: 400 {@code
     * JOB_INVALID}.
     */
    public static List<Reference> references(JsonNode definition) {
        Map<String, Reference> found = new LinkedHashMap<>();
        if (definition == null || definition.get("tasks") == null) {
            return List.of();
        }
        for (JsonNode task : definition.get("tasks").values()) {
            JsonNode connector = task.path("params").path("connector");
            String type = connector.path("type").asString("");
            if (!TYPES.contains(type)) {
                continue;
            }
            String id = connector.path("options").path("connection").asString("").strip().toLowerCase(Locale.ROOT);
            if (id.isEmpty()) {
                continue;
            }
            prefix(id);
            boolean write = "write".equals(task.path("type").asString(""));
            Reference before = found.get(id);
            if (before != null && !before.type().equals(type)) {
                throw StandardErrorCodes.JOB_INVALID.wrapAsException("the connection " + id + " is cited as " + before.type() + " and as " + type);
            }
            found.put(id, new Reference(id, type, write || (before != null && before.write())));
        }
        return new ArrayList<>(found.values());
    }
}
