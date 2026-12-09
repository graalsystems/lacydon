// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.k8s;

import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.LowCodeOptions;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Dette 34 : le mot de passe SQL d'un DAG low-code est un secret de la plateforme, remis au pod
 * seulement si l'IDENTITÉ du job peut le lire — jamais d'après les droits du lanceur.
 */
class LowCodeSecretsTest {

    private static final String DAG = """
            {"id": "dag", "tasks": [{"id": "lire", "type": "read", "params": {"type": "sql", "connector": {"type": "sql"},
              "object": {"type": "jdbc", "url": "postgresql://db.example", "port": "5432", "db": "d", "table": "t", "user": "u",
                "password": "${secret:%s}"}}}]}""";

    private final Tenant tenant = new Tenant();
    private final RbacService rbac = Mockito.mock(RbacService.class);
    private final SecretManagerInputPort secrets = Mockito.mock(SecretManagerInputPort.class);
    private final LowCodeSecrets lowCodeSecrets = new LowCodeSecrets(this.secrets, this.rbac, "", null);

    {
        this.tenant.setId("t");
    }

    private static Job job(String secretId) {
        Job job = new Job();
        job.setId("j");
        job.setProjectId("projet");
        job.setIdentityId("identite");
        LowCodeOptions options = new LowCodeOptions();
        options.setDefinition(JsonMapper.builder().build().readTree(DAG.formatted(secretId)));
        job.setOptions(options);
        return job;
    }

    /** Les labels d'un secret bien rattaché : le projet du job, la base du DAG (db:5432). */
    private static final Map<String, String> BOUND = Map.of(LowCodeCredentials.PROJECT_LABEL, "projet", LowCodeCredentials.SECRET_HOST_LABEL, "db.example:5432");

    private static Secret secret(String id, String value, Map<String, String> labels) {
        Secret secret = new Secret();
        secret.setId(id);
        secret.setData(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
        secret.setLabels(labels);
        return secret;
    }

    private void grant(String id, boolean granted) {
        Mockito.when(this.rbac.hasPermission(eq(this.tenant), eq(Scope.of(CommonActions.SECRET, id, CommonActions.SECRET_READ)), eq("client"), eq("identite")))
                .thenReturn(Mono.just(granted));
    }

    @Test
    @DisplayName("l'identité du job lit le secret : sa valeur, sous LOWCODE_SECRET_<ID>")
    void grantedSecretIsDelivered() {
        grant("pg-1", true);
        Mockito.when(this.secrets.findSecretById(any(), eq("pg-1"))).thenReturn(Mono.just(secret("pg-1", "mot-de-passe-de-test", BOUND)));

        LowCodeSecrets.Resolved resolved = this.lowCodeSecrets.resolve(this.tenant, job("pg-1"), new JobRun()).block();
        assertThat(resolved.env()).containsExactly(Map.entry("LOWCODE_SECRET_PG_1", "mot-de-passe-de-test"));
        assertThat(resolved.hosts()).as("la seule destination ouverte au run").containsExactly("db.example:5432");
        assertThat(resolved.toString()).doesNotContain("mot-de-passe-de-test");
    }

    @Test
    @DisplayName("une valeur de secret qui n'est pas du base64 : 400 LOWCODE_SECRET nommé, plus un 500 « Illegal base64 character »")
    void aValueThatIsNotBase64IsANamedRefusal() {
        grant("pg-1", true);
        Secret clair = secret("pg-1", "x", BOUND);
        clair.setData("mot_de_passe-en-clair");
        Mockito.when(this.secrets.findSecretById(any(), eq("pg-1"))).thenReturn(Mono.just(clair));
        assertThatThrownBy(() -> this.lowCodeSecrets.boundSecret(this.tenant, job("pg-1"), "pg-1", "db.example:5432",
                () -> new IllegalStateException("refus")).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("LOWCODE_SECRET").hasMessageContaining("is not base64")
                .hasMessageNotContaining("mot_de_passe-en-clair");
    }

    @Test
    @DisplayName("l'identité n'a pas /secret/read : 400 LOWCODE_SECRET, et le secret n'est même pas ouvert")
    void notGrantedIsRefusedWithoutOpening() {
        grant("pg-1", false);
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, job("pg-1"), new JobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("LOWCODE_SECRET");
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(any(), any());
    }

    @Test
    @DisplayName("un secret de BUCKET (label bucket) n'est jamais remis par ce chemin")
    void bucketSecretIsRefused() {
        grant("cle-s3", true);
        Mockito.when(this.secrets.findSecretById(any(), eq("cle-s3")))
                .thenReturn(Mono.just(secret("cle-s3", "x", Map.of(LowCodeCredentials.SECRET_BUCKET_LABEL, "b1", LowCodeCredentials.PROJECT_LABEL, "projet", LowCodeCredentials.SECRET_HOST_LABEL, "db.example:5432"))));
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, job("cle-s3"), new JobRun()).block())
                .hasMessageContaining("LOWCODE_SECRET");
    }

    @Test
    @DisplayName("une keytab (label kerberos-keytab) ne part jamais en LOWCODE_SECRET ; le chemin des keytabs ne remet qu'elles")
    void keytabNeverReachesTheMainContainer() {
        grant("keytab", true);
        Map<String, String> keytab = Map.of(LowCodeCredentials.PROJECT_LABEL, "projet", LowCodeCredentials.SECRET_HOST_LABEL,
                "db.example:5432", LowCodeCredentials.SECRET_KEYTAB_LABEL, "true");
        Mockito.when(this.secrets.findSecretById(any(), eq("keytab"))).thenReturn(Mono.just(secret("keytab", "x", keytab)));
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, job("keytab"), new JobRun()).block())
                .hasMessageContaining("LOWCODE_SECRET");
        assertThat(this.lowCodeSecrets.boundSecretData(this.tenant, job("keytab"), "keytab", "db.example:5432").block())
                .isEqualTo(Base64.getEncoder().encodeToString("x".getBytes(StandardCharsets.UTF_8)));

        grant("pg-1", true);
        Mockito.when(this.secrets.findSecretById(any(), eq("pg-1"))).thenReturn(Mono.just(secret("pg-1", "mot-de-passe-de-test", BOUND)));
        assertThatThrownBy(() -> this.lowCodeSecrets.boundSecretData(this.tenant, job("pg-1"), "pg-1", "db.example:5432").block())
                .as("un mot de passe n'est pas une keytab").hasMessageContaining("LOWCODE_SECRET");
    }

    @Test
    @DisplayName("jamais vers le cluster d'un device ; et la définition FIGÉE du run l'emporte sur celle du job")
    void deviceRefusedAndFrozenDefinitionWins() {
        JobRun onDevice = new JobRun();
        onDevice.setDeviceId("device");
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, job("pg-1"), onDevice).block())
                .hasMessageContaining("LOWCODE_SECRET");

        grant("fige", true);
        Mockito.when(this.secrets.findSecretById(any(), eq("fige"))).thenReturn(Mono.just(secret("fige", "v", BOUND)));
        JobRun frozen = new JobRun();
        frozen.setMetadata(new Metadata());
        frozen.getMetadata().set(LowCodeCredentials.RUN_DEFINITION, DAG.formatted("fige"));
        assertThat(this.lowCodeSecrets.resolve(this.tenant, job("courant"), frozen).block().env()).containsOnlyKeys("LOWCODE_SECRET_FIGE");
    }

    @Test
    @DisplayName("revue du 2026-10-02 (3) : sans le label du projet du job, ou avec un autre projet, refusé — le droit de l'identité ne suffit pas")
    void projectLabelIsRequired() {
        grant("pg-1", true);
        for (Map<String, String> labels : java.util.List.of(
                Map.of(LowCodeCredentials.SECRET_HOST_LABEL, "db.example:5432"),
                Map.of(LowCodeCredentials.PROJECT_LABEL, "autre-projet", LowCodeCredentials.SECRET_HOST_LABEL, "db.example:5432"))) {
            Mockito.when(this.secrets.findSecretById(any(), eq("pg-1"))).thenReturn(Mono.just(secret("pg-1", "x", labels)));
            assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, job("pg-1"), new JobRun()).block())
                    .as(labels.toString()).hasMessageContaining("LOWCODE_SECRET");
        }
    }

    @Test
    @DisplayName("revue du 2026-10-02 (2) : le secret est lié à SA destination ; un DAG qui vise un autre hôte ne le reçoit pas")
    void hostLabelMustMatchTheFrozenDestination() {
        grant("pg-1", true);
        Mockito.when(this.secrets.findSecretById(any(), eq("pg-1")))
                .thenReturn(Mono.just(secret("pg-1", "x", Map.of(LowCodeCredentials.PROJECT_LABEL, "projet", LowCodeCredentials.SECRET_HOST_LABEL, "base-legitime:5432"))));
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, job("pg-1"), new JobRun()).block())
                .hasMessageContaining("LOWCODE_SECRET");

        // Le même secret vers deux destinations : refusé, on ne choisit pas.
        Job twoHosts = job("pg-1");
        ((LowCodeOptions) twoHosts.getOptions()).setDefinition(JsonMapper.builder().build().readTree("""
                {"id": "dag", "tasks": [
                  {"id": "a", "type": "read", "params": {"type": "sql", "connector": {"type": "sql"}, "object": {"type": "jdbc",
                    "url": "postgresql://db.example", "port": "5432", "db": "d", "table": "t", "user": "u", "password": "${secret:pg-1}"}}},
                  {"id": "b", "type": "read", "params": {"type": "sql", "connector": {"type": "sql"}, "object": {"type": "jdbc",
                    "url": "postgresql://ailleurs", "port": "5432", "db": "d", "table": "t", "user": "u", "password": "${secret:pg-1}"}}}]}"""));
        Mockito.when(this.secrets.findSecretById(any(), eq("pg-1"))).thenReturn(Mono.just(secret("pg-1", "x", BOUND)));
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, twoHosts, new JobRun()).block())
                .hasMessageContaining("LOWCODE_SECRET");
    }

    @Test
    @DisplayName("identité vide : refusé sans rien interroger ; plus de 16 secrets : refusé")
    void emptyIdentityAndTooManySecrets() {
        Job noIdentity = job("pg-1");
        noIdentity.setIdentityId(" ");
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, noIdentity, new JobRun()).block())
                .hasMessageContaining("LOWCODE_SECRET");
        Mockito.verifyNoInteractions(this.rbac, this.secrets);

        StringBuilder tasks = new StringBuilder();
        for (int i = 0; i < LowCodeSecrets.MAX_SECRETS + 1; i++) {
            tasks.append(i == 0 ? "" : ",").append("""
                    {"id": "t%d", "type": "read", "params": {"type": "sql", "connector": {"type": "sql"}, "object": {"type": "jdbc",
                      "url": "postgresql://db.example", "port": "5432", "db": "d", "table": "t", "user": "u", "password": "${secret:s%d}"}}}""".formatted(i, i));
        }
        Job many = job("pg-1");
        ((LowCodeOptions) many.getOptions()).setDefinition(JsonMapper.builder().build().readTree("{\"id\": \"dag\", \"tasks\": [" + tasks + "]}"));
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, many, new JobRun()).block())
                .hasMessageContaining("LOWCODE_SECRET").hasMessageContaining("at most");
    }

    @Test
    @DisplayName("le LANCEUR n'entre pas dans la décision : seules les affectations de l'identité (principal client) sont consultées")
    void launcherHasNoInfluence() {
        grant("pg-1", true);
        Mockito.when(this.secrets.findSecretById(any(), eq("pg-1"))).thenReturn(Mono.just(secret("pg-1", "v", BOUND)));
        this.lowCodeSecrets.resolve(this.tenant, job("pg-1"), new JobRun()).block();
        Mockito.verify(this.rbac).hasPermission(eq(this.tenant), any(Scope.class), eq("client"), eq("identite"));
        Mockito.verify(this.rbac, Mockito.never()).hasPermission(any(), any(Scope.class));
        Mockito.verify(this.rbac, Mockito.never()).hasPermission(any(), any(), any(String.class));
    }

    // --- ADR 0114, lot K2 (PR 3) : la clé d'une identité Kerberos -------------------------------------------------------

    private static Map<String, String> kerberosLabels(String kind, String realm) {
        Map<String, String> labels = new java.util.LinkedHashMap<>();
        labels.put(LowCodeCredentials.PROJECT_LABEL, "projet");
        labels.put(kind, "true");
        labels.put(LowCodeCredentials.SECRET_REALM_LABEL, realm);
        return labels;
    }

    @Test
    @DisplayName("K2 : la clé d'une identité — l'identité du JOB lit le secret, projet, label de SA source et de son realm ; valeur en base64")
    void identityKeyIsDeliveredToTheJobIdentity() {
        grant("kt-1", true);
        Mockito.when(this.secrets.findSecretById(any(), eq("kt-1")))
                .thenReturn(Mono.just(secret("kt-1", "keytab", kerberosLabels(LowCodeCredentials.SECRET_KEYTAB_LABEL, "AD.ACME.FR"))));
        assertThat(this.lowCodeSecrets.kerberosSecret(this.tenant, job("kt-1"), "kt-1", "keytab", "AD.ACME.FR").block())
                .isEqualTo(Base64.getEncoder().encodeToString("keytab".getBytes(StandardCharsets.UTF_8)));
        grant("pw-1", true);
        Mockito.when(this.secrets.findSecretById(any(), eq("pw-1")))
                .thenReturn(Mono.just(secret("pw-1", "s3cr3t", kerberosLabels(LowCodeCredentials.SECRET_PASSWORD_LABEL, "AD.ACME.FR"))));
        assertThat(this.lowCodeSecrets.kerberosSecret(this.tenant, job("pw-1"), "pw-1", "password", "AD.ACME.FR").block())
                .as("le base64, décodé par le script de kinit seulement").isEqualTo(Base64.getEncoder().encodeToString("s3cr3t".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    @DisplayName("K2 (revue de #941, n° 1) : éditeur sans /secret/read — l'identité du job n'a pas le droit : run refusé, le secret n'est même pas ouvert")
    void editorWithoutSecretReadCannotUseAnotherOnesKeytab() {
        grant("kt-alice", false);
        assertThatThrownBy(() -> this.lowCodeSecrets.kerberosSecret(this.tenant, job("kt-alice"), "kt-alice", "keytab", "AD.ACME.FR").block())
                .isInstanceOf(InternalException.class).hasMessageContaining("LOWCODE_SECRET").hasMessageContaining("Kerberos identity");
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(any(), any());
    }

    @Test
    @DisplayName("K2 : labels relus au lancement — autre projet, autre realm, autre source, les deux labels, secret de bucket ou TENU : refusé")
    void identityKeyLabelsAreReadAgainAtLaunch() {
        grant("k", true);
        List<Map<String, String>> refused = new java.util.ArrayList<>();
        Map<String, String> otherProject = kerberosLabels(LowCodeCredentials.SECRET_KEYTAB_LABEL, "AD.ACME.FR");
        otherProject.put(LowCodeCredentials.PROJECT_LABEL, "autre");
        refused.add(otherProject);
        refused.add(kerberosLabels(LowCodeCredentials.SECRET_KEYTAB_LABEL, "AUTRE.FR"));
        refused.add(kerberosLabels(LowCodeCredentials.SECRET_PASSWORD_LABEL, "AD.ACME.FR"));
        Map<String, String> both = kerberosLabels(LowCodeCredentials.SECRET_KEYTAB_LABEL, "AD.ACME.FR");
        both.put(LowCodeCredentials.SECRET_PASSWORD_LABEL, "true");
        refused.add(both);
        Map<String, String> bucket = kerberosLabels(LowCodeCredentials.SECRET_KEYTAB_LABEL, "AD.ACME.FR");
        bucket.put(LowCodeCredentials.SECRET_BUCKET_LABEL, "b1");
        refused.add(bucket);
        Map<String, String> held = kerberosLabels(LowCodeCredentials.SECRET_KEYTAB_LABEL, "AD.ACME.FR");
        held.put(graal.systems.system.HeldSecrets.KDC_ROOT_LABEL, "kdc-1");
        refused.add(held);
        for (Map<String, String> labels : refused) {
            Mockito.when(this.secrets.findSecretById(any(), eq("k"))).thenReturn(Mono.just(secret("k", "keytab", labels)));
            assertThatThrownBy(() -> this.lowCodeSecrets.kerberosSecret(this.tenant, job("k"), "k", "keytab", "AD.ACME.FR").block())
                    .as(labels.toString()).isInstanceOf(InternalException.class).hasMessageContaining("LOWCODE_SECRET");
        }
    }

    @Test
    @DisplayName("K2 (écart n° 3 de #941) : le mot de passe d'une identité ne part JAMAIS en LOWCODE_SECRET_* ni par le chemin binaire, même avec lowcode-host")
    void identityPasswordNeverReachesTheMainContainer() {
        grant("pw", true);
        Map<String, String> labels = kerberosLabels(LowCodeCredentials.SECRET_PASSWORD_LABEL, "AD.ACME.FR");
        labels.put(LowCodeCredentials.SECRET_HOST_LABEL, "db.example:5432");
        Mockito.when(this.secrets.findSecretById(any(), eq("pw"))).thenReturn(Mono.just(secret("pw", "s3cr3t", labels)));
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, job("pw"), new JobRun()).block()).hasMessageContaining("LOWCODE_SECRET");
        assertThatThrownBy(() -> this.lowCodeSecrets.boundSecret(this.tenant, job("pw"), "pw", "db.example:5432", () -> new IllegalStateException("refus")).block())
                .hasMessageContaining("refus");
        assertThatThrownBy(() -> this.lowCodeSecrets.boundSecretData(this.tenant, job("pw"), "pw", "db.example:5432").block())
                .hasMessageContaining("LOWCODE_SECRET");
    }
}
