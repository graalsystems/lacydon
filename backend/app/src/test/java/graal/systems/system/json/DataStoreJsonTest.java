package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.DataStore;
import graal.systems.system.DataStoreReplication;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Revue de sécurité du 2026-11-14 (constat 3) : {@code adminSecretId} sortait dans le JSON d'un magasin ({@code GET
 * /datastores/{id}}), seul des trois identifiants de secret. Aucun champ {@code *SecretId} / {@code *_secret_id} ne sort,
 * et un corps qui les écrit est ignoré.
 */
class DataStoreJsonTest {

    private static ObjectMapper mapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        return builder.build();
    }

    private static List<String> keys(JsonNode node, String path, List<String> into) {
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> field : node.properties()) {
                into.add(path + field.getKey());
                keys(field.getValue(), path + field.getKey() + ".", into);
            }
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                keys(element, path, into);
            }
        }
        return into;
    }

    @Test
    @DisplayName("aucun identifiant de secret dans le JSON d'un magasin (lecture, écriture, administration)")
    void noSecretIdIsSerialised() {
        DataStore d = new DataStore();
        d.setId("ds-1");
        d.setName("recherche");
        d.setEngine("opensearch");
        d.setReplication(new DataStoreReplication(3, 2));
        d.setReadSecretId("held-read");
        d.setWriteSecretId("held-write");
        d.setAdminSecretId("held-admin");
        d.setStopped(true);
        String json = mapper().writeValueAsString(d);
        List<String> keys = keys(mapper().readTree(json), "", new ArrayList<>());
        assertThat(keys).isNotEmpty().contains("id", "engine");
        assertThat(keys).as("clés qui nomment un secret").noneMatch(k -> k.toLowerCase(java.util.Locale.ROOT).matches(".*secret_?id.*"));
        assertThat(json).doesNotContain("held-read", "held-write", "held-admin").doesNotContain("stopped");
    }

    @Test
    @DisplayName("un corps qui écrit un identifiant de secret (snake_case ou camelCase) est ignoré")
    void noSecretIdIsRead() {
        String body = "{\"name\":\"x\",\"engine\":\"qdrant\",\"read_secret_id\":\"a\",\"write_secret_id\":\"b\",\"admin_secret_id\":\"c\","
                + "\"readSecretId\":\"a\",\"writeSecretId\":\"b\",\"adminSecretId\":\"c\"}";
        DataStore d = mapper().readValue(body, DataStore.class);
        assertThat(d.getReadSecretId()).isNull();
        assertThat(d.getWriteSecretId()).isNull();
        assertThat(d.getAdminSecretId()).isNull();
    }
}
