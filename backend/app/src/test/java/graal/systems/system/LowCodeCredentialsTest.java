// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import graal.systems.core.InternalException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatNoException;

/**
 * fix/lowcode-definition (2026-09-29) : un DAG low-code ne porte que des RÉFÉRENCES d'environnement.
 * Les valeurs « littérales » ci-dessous sont des marqueurs inertes, pas des clés.
 */
class LowCodeCredentialsTest {

    private static final String LITERAL = "PLACEHOLDER-NOT-A-KEY";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    static JsonNode dag(String accessKey, String secretKey) {
        return MAPPER.readTree("""
                {"id": "dag", "tasks": [
                  {"id": "lire", "type": "read", "params": {"type": "file",
                    "object": {"type": "parquet", "path": "raw/x"},
                    "connector": {"type": "s3", "options": {"bucket": "energie-demo",
                      "access_key": "%s", "secret_key": "%s", "endpoint": "${AWS_ENDPOINT_URL}"}}}},
                  {"id": "ecrire", "type": "write", "dependency": ["lire"], "params": {"type": "file",
                    "object": {"type": "parquet", "path": "curated/x"},
                    "connector": {"type": "s3", "options": {"bucket": "energie-demo"}}}}]}
                """.formatted(accessKey, secretKey));
    }

    @Test
    @DisplayName("les références aux noms fixes passent, une clé absente aussi (défaut du moteur)")
    void referencesPass() {
        assertThat(LowCodeCredentials.literalCredentials(dag("${AWS_ACCESS_KEY_ID}", "${AWS_SECRET_ACCESS_KEY}"))).isEmpty();
        assertThatNoException().isThrownBy(() -> LowCodeCredentials.check(dag("${AWS_ACCESS_KEY_ID}", "${AWS_SECRET_ACCESS_KEY}"), "job definition"));
    }

    @Test
    @DisplayName("une clé littérale, ou un autre nom de variable, est refusée en nommant le chemin, jamais la valeur")
    void literalsAreRefusedByPath() {
        JsonNode dag = dag(LITERAL, "${GRAAL_IDENTITY_SECRET}");
        assertThat(LowCodeCredentials.literalCredentials(dag)).containsExactly(
                "/tasks/0/params/connector/options/access_key",
                "/tasks/0/params/connector/options/secret_key");
        assertThatThrownBy(() -> LowCodeCredentials.check(dag, "job definition"))
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("LOWCODE_LITERAL_CREDENTIALS")
                .hasMessageContaining("/tasks/0/params/connector/options/access_key")
                .hasMessageNotContaining(LITERAL);
    }

    @Test
    @DisplayName("les métadonnées d'un graphe sont balayées en profondeur (cartes et listes)")
    void graphMetadataIsScannedDeeply() {
        Map<String, Object> metadata = Map.of("flow", Map.of("nodes", List.of(
                Map.of("id", "readS3", "params", Map.of("path", "s3://energie-demo/raw/")),
                Map.of("id", "legacy", "params", Map.of("connector", Map.of("options", Map.of("secret_key", LITERAL)))))));
        assertThat(LowCodeCredentials.literalCredentials(metadata)).containsExactly("/flow/nodes/1/params/connector/options/secret_key");
        assertThat(LowCodeCredentials.literalCredentials(Map.of("flow", Map.of("nodes", List.of())))).isEmpty();
    }

    @Test
    @DisplayName("les buckets S3 du DAG, sans doublon")
    void s3Buckets() {
        assertThat(LowCodeCredentials.s3Buckets(dag("${AWS_ACCESS_KEY_ID}", "${AWS_SECRET_ACCESS_KEY}"))).containsExactly("energie-demo");
        assertThat(LowCodeCredentials.s3Buckets(MAPPER.readTree("{\"tasks\": []}"))).isEmpty();
        assertThat(LowCodeCredentials.s3Buckets(null)).isEmpty();
    }

    @Test
    @DisplayName("un endpoint S3 choisi par le DAG est refusé : absent ou ${AWS_ENDPOINT_URL} seulement")
    void literalEndpointIsRefused() {
        JsonNode dag = MAPPER.readTree("""
                {"tasks": [{"id": "ecrire", "type": "write", "params": {"connector": {"type": "s3",
                  "options": {"bucket": "b", "endpoint": "https://attaquant.example"}}}}]}
                """);
        assertThat(LowCodeCredentials.literalCredentials(dag)).containsExactly("/tasks/0/params/connector/options/endpoint");
        assertThatThrownBy(() -> LowCodeCredentials.check(dag, "job definition"))
                .hasMessageContaining("LOWCODE_LITERAL_CREDENTIALS").hasMessageNotContaining("attaquant");
        // Le même refus dans des métadonnées de graphe (cartes) :
        assertThat(LowCodeCredentials.literalCredentials(Map.of("dag", Map.of("type", "s3",
                "options", Map.of("bucket", "b", "endpoint", "http://x"))))).containsExactly("/dag/options/endpoint");
        assertThat(LowCodeCredentials.literalCredentials(Map.of("dag", Map.of("type", "s3",
                "options", Map.of("bucket", "b", "endpoint", "${AWS_ENDPOINT_URL}"))))).isEmpty();
    }

    @Test
    @DisplayName("des métadonnées rangées sous forme de CHAÎNE JSON sont relues et balayées")
    void jsonStringsAreParsed() {
        String dagAsString = dag(LITERAL, "${AWS_SECRET_ACCESS_KEY}").toString();
        assertThat(LowCodeCredentials.literalCredentials(Map.of("dag", dagAsString)))
                .containsExactly("/dag/tasks/0/params/connector/options/access_key");
        assertThat(LowCodeCredentials.literalCredentials(MAPPER.readTree("{\"dag\": " + MAPPER.writeValueAsString(dagAsString) + "}")))
                .containsExactly("/dag/tasks/0/params/connector/options/access_key");
        assertThat(LowCodeCredentials.literalCredentials(Map.of("note", "{pas du json"))).isEmpty();
    }

    @Test
    @DisplayName("writesS3 : vrai dès qu'une tâche write vise un connecteur S3 ; empreinte SHA-256 stable")
    void writesS3AndFingerprint() {
        assertThat(LowCodeCredentials.writesS3(dag("${AWS_ACCESS_KEY_ID}", "${AWS_SECRET_ACCESS_KEY}"))).isTrue();
        assertThat(LowCodeCredentials.writesS3(MAPPER.readTree("{\"tasks\": [{\"type\": \"read\", \"params\": {\"connector\": {\"type\": \"s3\"}}}]}"))).isFalse();
        assertThat(LowCodeCredentials.sha256("abc")).isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    static JsonNode sqlAndAzure(String password, String sasToken) {
        return MAPPER.readTree("""
                {"id": "dag", "tasks": [
                  {"id": "lire", "type": "read", "params": {"type": "sql", "connector": {"type": "sql"},
                    "object": {"type": "jdbc", "url": "postgresql://db", "port": "5432", "db": "d", "table": "t",
                      "user": "u", "password": "%s"}}},
                  {"id": "ecrire", "type": "write", "dependency": ["lire"], "params": {"type": "file",
                    "object": {"type": "parquet", "path": "x"},
                    "connector": {"type": "azure", "options": {"storage_name": "acct", "container": "conteneur", "sas_token": "%s"}}}}]}
                """.formatted(password, sasToken));
    }

    @Test
    @DisplayName("dette 34 : mot de passe SQL et jeton SAS littéraux refusés par leur chemin, jamais leur valeur ; une référence ${secret:<id>} passe")
    void sqlPasswordAndSasTokenMustBeSecretReferences() {
        JsonNode literal = sqlAndAzure(LITERAL, LITERAL + "-sas");
        assertThat(LowCodeCredentials.literalCredentials(literal)).containsExactly(
                "/tasks/0/params/object/password",
                "/tasks/1/params/connector/options/sas_token");
        assertThatThrownBy(() -> LowCodeCredentials.check(literal, "job definition"))
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("LOWCODE_LITERAL_CREDENTIALS")
                .hasMessageNotContaining(LITERAL);
        for (String wrong : List.of("${LOWCODE_SECRET_X}", "${secret:UPPER}", "${secret:a b}", "${secret:}", "")) {
            assertThat(LowCodeCredentials.literalCredentials(sqlAndAzure(wrong, "${secret:ok}"))).as(wrong).hasSize(1);
        }
        JsonNode references = sqlAndAzure("${secret:4f2a9c1e-0b7d}", "${secret:sas-1}");
        assertThatNoException().isThrownBy(() -> LowCodeCredentials.check(references, "job definition"));
        assertThat(LowCodeCredentials.secretIds(references)).containsExactly("4f2a9c1e-0b7d", "sas-1");
        assertThat(LowCodeCredentials.secretEnv("4f2a9c1e-0b7d")).as("même règle que le moteur").isEqualTo("LOWCODE_SECRET_4F2A9C1E_0B7D");
    }

    @Test
    @DisplayName("revue du 2026-10-02 (2) : la destination a une forme fermée (url schéma://hôte, base, compte et conteneur Azure)")
    void destinationsAreClosedForms() {
        String sql = """
                {"tasks": [{"id": "a", "type": "read", "params": {"type": "sql", "connector": {"type": "sql"}, "object": {"type": "jdbc",
                  "url": "%s", "port": "5432", "db": "%s", "table": "t", "user": "u", "password": "${secret:pg}"}}}]}""";
        assertThat(LowCodeCredentials.literalCredentials(MAPPER.readTree(sql.formatted("postgresql://db", "base")))).isEmpty();
        assertThat(LowCodeCredentials.literalCredentials(MAPPER.readTree(sql.formatted("postgresql://evil.example/x?", "base"))))
                .containsExactly("/tasks/0/params/object/url");
        assertThat(LowCodeCredentials.literalCredentials(MAPPER.readTree(sql.formatted("postgresql://u:p@db", "b?sslmode=disable"))))
                .containsExactly("/tasks/0/params/object/url", "/tasks/0/params/object/db");
        assertThat(LowCodeCredentials.literalCredentials(MAPPER.readTree("""
                {"tasks": [{"id": "a", "type": "read", "params": {"type": "file", "connector": {"type": "azure",
                  "options": {"storage_name": "evil.example/x?", "container": "c", "sas_token": "${secret:sas}"}}}}]}""")))
                .containsExactly("/tasks/0/params/connector/options/storage_name", "/tasks/0/params/connector/options/container");
    }

    @Test
    @DisplayName("la destination de chaque secret : hôte:port d'une base, compte.blob.core.windows.net pour Azure")
    void secretHosts() {
        JsonNode dag = sqlAndAzure("${secret:pg}", "${secret:sas}");
        assertThat(LowCodeCredentials.secretHosts(dag)).containsExactly(
                Map.entry("pg", java.util.Set.of("db:5432")),
                Map.entry("sas", java.util.Set.of("acct.blob.core.windows.net:443")));
    }
}
