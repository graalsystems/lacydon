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
 * Lot L07: the SFTP, REST API, HDFS, CDC and multi-DBMS SQL connectors seen by graal-api — secrets
 * by reference only, destination of each secret (for the {@code lowcode-host} label and
 * the egress), destinations without a secret to be declared by a connection of the project.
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
            + "{\"url\":\"mysql://db.example.com\",\"db\":\"ventes\",\"table\":\"orders\",\"user\":\"u\",\"password\":\"${secret:db-pass}\"}}}";
    private static final String HDFS = "{\"id\":\"f\",\"type\":\"read\",\"params\":{\"type\":\"file\",\"connector\":{\"type\":\"hdfs\",\"options\":"
            + "{\"namenode\":\"nn.example.com\",\"user\":\"graal\"}},\"object\":{\"type\":\"csv\",\"path\":\"/data/x\"}}}";
    private static final String PUBLIC_API = "{\"id\":\"p\",\"type\":\"read\",\"params\":{\"type\":\"http\",\"connector\":{\"type\":\"http\",\"options\":"
            + "{\"base_url\":\"http://open.example.org:8080\",\"auth\":{\"type\":\"none\"}}},\"object\":{\"path\":\"/x\"}}}";

    @Test
    @DisplayName("SFTP and REST API: a literal password, key or token is refused; a reference passes")
    void literalSecretsAreRefused() {
        assertThat(LowCodeCredentials.literalCredentials(dag(SFTP.formatted("motdepasse")))).containsExactly("/tasks/0/params/connector/options/password");
        assertThat(LowCodeCredentials.literalCredentials(dag(HTTP.formatted("eyJhbGciOi")))).containsExactly("/tasks/0/params/connector/options/auth/token");
        assertThat(LowCodeCredentials.literalCredentials(dag(SFTP.formatted("${secret:sftp-pass}")))).isEmpty();
        assertThat(LowCodeCredentials.literalCredentials(dag(HTTP.formatted("${secret:api-token}")))).isEmpty();
        String key = SFTP.formatted("${secret:x}").replace("\"password\":\"${secret:x}\"", "\"private_key\":\"-----BEGIN OPENSSH PRIVATE KEY-----\"");
        assertThat(LowCodeCredentials.literalCredentials(dag(key))).containsExactly("/tasks/0/params/connector/options/private_key");
    }

    @Test
    @DisplayName("each secret has ITS destination: SFTP host:22, API host:443, MySQL host:3306 (default port of the DBMS)")
    void secretDestinations() {
        Map<String, Set<String>> hosts = LowCodeCredentials.secretHosts(dag(String.join(",",
                SFTP.formatted("${secret:sftp-pass}"), HTTP.formatted("${secret:api-token}"), MYSQL)));
        assertThat(hosts).containsEntry("sftp-pass", Set.of("sftp.example.com:22"))
                .containsEntry("api-token", Set.of("api.example.com:443"))
                .containsEntry("db-pass", Set.of("db.example.com:3306"));
        assertThat(LowCodeCredentials.secretIds(dag(HTTP.formatted("${secret:api-token}")))).containsExactly("api-token");
    }

    @Test
    @DisplayName("destinations without a secret: HDFS namenode (WebHDFS and RPC), public API; an authenticated API is not one")
    void connectorHosts() {
        assertThat(LowCodeCredentials.connectorHosts(dag(HDFS + "," + PUBLIC_API + "," + HTTP.formatted("${secret:t}"))))
                .containsExactly("nn.example.com:9870", "nn.example.com:8020", "open.example.org:8080");
    }

    @Test
    @DisplayName("closed shape of the destinations: an SFTP host or an API URL that carry anything other than a host are refused")
    void closedDestinations() {
        String injected = SFTP.formatted("${secret:p}").replace("sftp.example.com", "evil.example/x?");
        assertThat(LowCodeCredentials.literalCredentials(dag(injected))).contains("/tasks/0/params/connector/options/host");
        String path = HTTP.formatted("${secret:t}").replace("https://api.example.com", "https://api.example.com/v1?k=1");
        assertThat(LowCodeCredentials.literalCredentials(dag(path))).contains("/tasks/0/params/connector/options/base_url");
    }
}
