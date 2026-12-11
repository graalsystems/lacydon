package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.AdoptOptions;
import graal.systems.system.PostgreSQLOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR 0119 : {@code options.adopt} lu et écrit avec les clés snake_case du contrat. */
class AdoptOptionsJsonTest {

    private static ObjectMapper mapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        return builder.build();
    }

    @Test
    @DisplayName("les clés snake_case de options.adopt sont lues (credentials_secret_id n'est plus ignoré)")
    void readsSnakeCaseKeys() throws Exception {
        PostgreSQLOptions options = mapper().readValue("""
                {"type":"postgresql","engine":"zalando","database":"analytics",
                 "adopt":{"credentials_secret_id":"sec-1","s3_wal_path":"s3://b/spilo/x/wal/17",
                          "s3_endpoint":"http://10.0.0.1:7480","s3_region":"fr-par","source_version":"17",
                          "parameters":{"max_connections":"300"}}}
                """, PostgreSQLOptions.class);
        AdoptOptions adopt = options.getAdopt();
        assertThat(options.isAdopted()).isTrue();
        assertThat(adopt.getCredentialsSecretId()).isEqualTo("sec-1");
        assertThat(adopt.getS3WalPath()).isEqualTo("s3://b/spilo/x/wal/17");
        assertThat(adopt.getS3Endpoint()).isEqualTo("http://10.0.0.1:7480");
        assertThat(adopt.getS3Region()).isEqualTo("fr-par");
        assertThat(adopt.getSourceVersion()).isEqualTo("17");
        assertThat(adopt.getParameters()).containsEntry("max_connections", "300");
    }

    @Test
    @DisplayName("options.adopt sort en snake_case")
    void writesSnakeCaseKeys() {
        AdoptOptions adopt = new AdoptOptions();
        adopt.setCredentialsSecretId("sec-1");
        adopt.setS3WalPath("s3://b/p");
        adopt.setSourceVersion("17");
        JsonNode json = mapper().valueToTree(adopt);
        assertThat(json.has("credentials_secret_id")).isTrue();
        assertThat(json.has("s3_wal_path")).isTrue();
        assertThat(json.has("source_version")).isTrue();
        assertThat(json.has("credentialsSecretId")).isFalse();
    }

    @Test
    @DisplayName("client_namespaces est lu et écrit en snake_case, et n'est pas un champ de la source")
    void clientNamespacesRoundTrip() throws Exception {
        AdoptOptions adopt = mapper().readValue("""
                {"credentials_secret_id":"sec-1","s3_wal_path":"s3://b/p","client_namespaces":["insights360","bi-1"]}
                """, AdoptOptions.class);
        assertThat(adopt.getClientNamespaces()).containsExactly("insights360", "bi-1");
        JsonNode json = mapper().valueToTree(adopt);
        assertThat(json.get("client_namespaces")).hasSize(2);
        assertThat(json.has("clientNamespaces")).isFalse();
        AdoptOptions other = new AdoptOptions();
        other.setCredentialsSecretId("sec-1");
        other.setS3WalPath("s3://b/p");
        assertThat(adopt.sameSourceAs(other)).isTrue();
        other.setS3WalPath("s3://b/q");
        assertThat(adopt.sameSourceAs(other)).isFalse();
    }

    @Test
    @DisplayName("backup_secret est lu et écrit en snake_case, et n'est pas un champ de la source")
    void backupSecretRoundTrip() throws Exception {
        AdoptOptions adopt = mapper().readValue("""
                {"credentials_secret_id":"sec-1","s3_wal_path":"s3://b/p","backup_secret":"dw-x-walg-prod"}
                """, AdoptOptions.class);
        assertThat(adopt.getBackupSecret()).isEqualTo("dw-x-walg-prod");
        JsonNode json = mapper().valueToTree(adopt);
        assertThat(json.get("backup_secret").asText()).isEqualTo("dw-x-walg-prod");
        assertThat(json.has("backupSecret")).isFalse();
        AdoptOptions other = new AdoptOptions();
        other.setCredentialsSecretId("sec-1");
        other.setS3WalPath("s3://b/p");
        assertThat(adopt.sameSourceAs(other)).isTrue();
    }
}
