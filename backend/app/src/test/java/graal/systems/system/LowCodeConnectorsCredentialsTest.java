package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lot L07 : les connecteurs SFTP, API REST, HDFS, CDC et SQL multi-SGBD vus par graal-api — secrets
 * par référence seulement, destination de chaque secret (pour le label {@code lowcode-host} et
 * l'egress), destinations sans secret à déclarer par une connexion du projet.
 */
class LowCodeConnectorsCredentialsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static JsonNode dag(String tasks) {
        return JSON.readTree("{\"id\":\"d\",\"tasks\":[" + tasks + "]}");
    }

    private static final String SFTP = "{\"id\":\"r\",\"type\":\"read\",\"params\":{\"type\":\"file\",\"connector\":{\"type\":\"sftp\",\"options\":"
            + "{\"host\":\"sftp.example.com\",\"username\":\"u\",\"password\":\"%s\",\"host_key\":\"SHA256:" + "A".repeat(43) + "\"}},"
            + "\"object\":{\"type\":\"csv\",\"path\":\"in/x\"}}}";
    private static final String HTTP = "{\"id\":\"h\",\"type\":\"read\",\"params\":{\"type\":\"http\",\"connector\":{\"type\":\"http\",\"options\":"
            + "{\"base_url\":\"https://api.example.com\",\"auth\":{\"type\":\"bearer\",\"token\":\"%s\"}}},\"object\":{\"path\":\"/v1/items\"}}}";
    private static final String MYSQL = "{\"id\":\"s\",\"type\":\"read\",\"params\":{\"type\":\"sql\",\"connector\":{\"type\":\"sql\"},\"object\":"
            + "{\"url\":\"mysql://db.example.com\",\"db\":\"ventes\",\"table\":\"commandes\",\"user\":\"u\",\"password\":\"${secret:db-pass}\"}}}";
    private static final String HDFS = "{\"id\":\"f\",\"type\":\"read\",\"params\":{\"type\":\"file\",\"connector\":{\"type\":\"hdfs\",\"options\":"
            + "{\"namenode\":\"nn.example.com\",\"user\":\"graal\"}},\"object\":{\"type\":\"csv\",\"path\":\"/data/x\"}}}";
    private static final String PUBLIC_API = "{\"id\":\"p\",\"type\":\"read\",\"params\":{\"type\":\"http\",\"connector\":{\"type\":\"http\",\"options\":"
            + "{\"base_url\":\"http://open.example.org:8080\",\"auth\":{\"type\":\"none\"}}},\"object\":{\"path\":\"/x\"}}}";

    @Test
    @DisplayName("SFTP et API REST : un mot de passe, une clé ou un jeton littéral est refusé ; une référence passe")
    void literalSecretsAreRefused() {
        assertThat(LowCodeCredentials.literalCredentials(dag(SFTP.formatted("motdepasse")))).containsExactly("/tasks/0/params/connector/options/password");
        assertThat(LowCodeCredentials.literalCredentials(dag(HTTP.formatted("eyJhbGciOi")))).containsExactly("/tasks/0/params/connector/options/auth/token");
        assertThat(LowCodeCredentials.literalCredentials(dag(SFTP.formatted("${secret:sftp-pass}")))).isEmpty();
        assertThat(LowCodeCredentials.literalCredentials(dag(HTTP.formatted("${secret:api-token}")))).isEmpty();
        String key = SFTP.formatted("${secret:x}").replace("\"password\":\"${secret:x}\"", "\"private_key\":\"-----BEGIN OPENSSH PRIVATE KEY-----\"");
        assertThat(LowCodeCredentials.literalCredentials(dag(key))).containsExactly("/tasks/0/params/connector/options/private_key");
    }

    @Test
    @DisplayName("chaque secret a SA destination : SFTP hôte:22, API hôte:443, MySQL hôte:3306 (port par défaut du SGBD)")
    void secretDestinations() {
        Map<String, Set<String>> hosts = LowCodeCredentials.secretHosts(dag(String.join(",",
                SFTP.formatted("${secret:sftp-pass}"), HTTP.formatted("${secret:api-token}"), MYSQL)));
        assertThat(hosts).containsEntry("sftp-pass", Set.of("sftp.example.com:22"))
                .containsEntry("api-token", Set.of("api.example.com:443"))
                .containsEntry("db-pass", Set.of("db.example.com:3306"));
        assertThat(LowCodeCredentials.secretIds(dag(HTTP.formatted("${secret:api-token}")))).containsExactly("api-token");
    }

    @Test
    @DisplayName("destinations sans secret : namenode HDFS (WebHDFS et RPC), API publique ; une API authentifiée n'en est pas une")
    void connectorHosts() {
        assertThat(LowCodeCredentials.connectorHosts(dag(HDFS + "," + PUBLIC_API + "," + HTTP.formatted("${secret:t}"))))
                .containsExactly("nn.example.com:9870", "nn.example.com:8020", "open.example.org:8080");
    }

    @Test
    @DisplayName("forme fermée des destinations : un hôte SFTP ou une URL d'API qui portent autre chose qu'un hôte sont refusés")
    void closedDestinations() {
        String injected = SFTP.formatted("${secret:p}").replace("sftp.example.com", "evil.example/x?");
        assertThat(LowCodeCredentials.literalCredentials(dag(injected))).contains("/tasks/0/params/connector/options/host");
        String path = HTTP.formatted("${secret:t}").replace("https://api.example.com", "https://api.example.com/v1?k=1");
        assertThat(LowCodeCredentials.literalCredentials(dag(path))).contains("/tasks/0/params/connector/options/base_url");
    }
}
