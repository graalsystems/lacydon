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
 * Les connexions qu'un DAG low-code CITE (ADR 0120 §4) : un connecteur {@code neo4j}, {@code milvus}, {@code qdrant} ou
 * {@code opensearch} ne porte que {@code options.connection} = l'UUID d'une connexion du projet ; graal-api la LIE au run
 * (liaison implicite, ADR 0109) et pose {@code <P>_BASE_URL}, {@code _HOST}, {@code _PORT}, {@code _USER},
 * {@code _PASSWORD}, {@code _SSLROOTCERT}, avec {@code <P>} = {@link #prefix}. Sans état, sans lecture : la forme
 * seulement ; les droits et la connexion se décident au lancement ({@code scheduler.k8s.ConnectionBindings}).
 */
public final class LowCodeConnections {

    public static final String PREFIX = "LOWCODE_CONN_";
    /** Les types de connecteur du low-code qui citent une connexion de magasin géré. */
    public static final List<String> TYPES = List.of(DataConnection.NEO4J, DataConnection.MILVUS, DataConnection.QDRANT, DataConnection.OPENSEARCH);
    /** Comme {@code codegen.CONNECTION_ID_PATTERN} du moteur. */
    static final Pattern UUID = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    /** Une connexion citée : son id (minuscules), le type du connecteur, et si une tâche {@code write} l'écrit. */
    public record Reference(String connectionId, String type, boolean write) {
    }

    private LowCodeConnections() {
    }

    /**
     * {@code LOWCODE_CONN_<UUID EN MAJUSCULES SANS TIRETS>} — 45 caractères, dans {@code ^[A-Z][A-Z0-9_]{0,47}$}. La
     * MÊME fonction que {@code codegen.connection_env_prefix} du moteur (parité :
     * {@code 00000000-0000-4000-8000-00000000abcd} → {@code LOWCODE_CONN_0000000000004000800000000000ABCD}).
     */
    public static String prefix(String connectionId) {
        if (connectionId == null || !UUID.matcher(connectionId).matches()) {
            throw StandardErrorCodes.JOB_INVALID.wrapAsException("a low-code connector cites a connection by its UUID, not " + connectionId);
        }
        return PREFIX + connectionId.replace("-", "").toUpperCase(Locale.ROOT);
    }

    /**
     * Les connexions citées par les connecteurs de magasin du DAG ({@code tasks.*.params.connector}), dans l'ordre, une
     * fois chacune ; une connexion lue ET écrite est {@code write}. Un connecteur sans {@code connection} est ignoré ici
     * (le moteur l'a déjà refusé en 422) ; deux types différents pour la même connexion : 400 {@code JOB_INVALID}.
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
