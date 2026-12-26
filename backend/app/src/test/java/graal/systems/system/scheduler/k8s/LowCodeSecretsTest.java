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
 * Debt 34: the SQL password of a low-code DAG is a platform secret, handed to the pod
 * only if the job's IDENTITY can read it — never based on the launcher's permissions.
 */
class LowCodeSecretsTest {

    private static final String DAG = """
            {"id": "dag", "tasks": [{"id": "read", "type": "read", "params": {"type": "sql", "connector": {"type": "sql"},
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
        job.setProjectId("project");
        job.setIdentityId("identity");
        LowCodeOptions options = new LowCodeOptions();
        options.setDefinition(JsonMapper.builder().build().readTree(DAG.formatted(secretId)));
        job.setOptions(options);
        return job;
    }

    /** The labels of a properly attached secret: the job's project, the DAG's database (db:5432). */
    private static final Map<String, String> BOUND = Map.of(LowCodeCredentials.PROJECT_LABEL, "project", LowCodeCredentials.SECRET_HOST_LABEL, "db.example:5432");

    private static Secret secret(String id, String value, Map<String, String> labels) {
        Secret secret = new Secret();
        secret.setId(id);
        secret.setData(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
        secret.setLabels(labels);
        return secret;
    }

    private void grant(String id, boolean granted) {
        Mockito.when(this.rbac.hasPermission(eq(this.tenant), eq(Scope.of(CommonActions.SECRET, id, CommonActions.SECRET_READ)), eq("client"), eq("identity")))
                .thenReturn(Mono.just(granted));
    }

    @Test
    @DisplayName("the job's identity reads the secret: its value, under LOWCODE_SECRET_<ID>")
    void grantedSecretIsDelivered() {
        grant("pg-1", true);
        Mockito.when(this.secrets.findSecretById(any(), eq("pg-1"))).thenReturn(Mono.just(secret("pg-1", "test-password", BOUND)));

        LowCodeSecrets.Resolved resolved = this.lowCodeSecrets.resolve(this.tenant, job("pg-1"), new JobRun()).block();
        assertThat(resolved.env()).containsExactly(Map.entry("LOWCODE_SECRET_PG_1", "test-password"));
        assertThat(resolved.hosts()).as("the only destination open to the run").containsExactly("db.example:5432");
        assertThat(resolved.toString()).doesNotContain("test-password");
    }

    /** A secret whose value was written as typed, never encoded. */
    private Secret written(String id, Map<String, String> labels) {
        grant(id, true);
        Secret clearText = secret(id, "x", labels);
        clearText.setData("clear-text-password");
        Mockito.when(this.secrets.findSecretById(any(), eq(id))).thenReturn(Mono.just(clearText));
        return clearText;
    }

    @Test
    @DisplayName("a secret of the DAG that is not base64: explicit 400 LOWCODE_SECRET, no longer a 500 'Illegal base64 character'")
    void aValueThatIsNotBase64IsANamedRefusal() {
        written("pg-1", BOUND);
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, job("pg-1"), new JobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("LOWCODE_SECRET").hasMessageContaining("is not base64")
                .hasMessageNotContaining("clear-text-password");
    }

    @Test
    @DisplayName("the secret of a bound connection that is not base64: 400 CONNECTION_SECRET that says to encode it")
    void aConnectionValueThatIsNotBase64IsANamedRefusal() {
        written("pg-1", BOUND);
        assertThatThrownBy(() -> this.lowCodeSecrets.boundSecret(this.tenant, job("pg-1"), "pg-1", "db.example:5432",
                () -> new IllegalStateException("refusal")).block())
                .satisfies(LowCodeSecretsTest::saysToEncode);
        assertThatThrownBy(() -> this.lowCodeSecrets.boundSecret(this.tenant, job("pg-1"), "pg-1", "db.example:5432").block())
                .satisfies(LowCodeSecretsTest::saysToEncode);
    }

    @Test
    @DisplayName("the client secret of a bound OAuth connection that is not base64: the same 400, no longer a 500")
    void anOAuthValueThatIsNotBase64IsANamedRefusal() {
        Map<String, String> labels = new java.util.HashMap<>(BOUND);
        labels.put(LowCodeCredentials.SECRET_API_HOST_LABEL, "api.example:443");
        written("oauth", labels);
        assertThatThrownBy(() -> this.lowCodeSecrets.boundSecret(this.tenant, job("oauth"), "oauth", "db.example:5432",
                "api.example:443", () -> new IllegalStateException("refusal")).block())
                .satisfies(LowCodeSecretsTest::saysToEncode);
    }

    @Test
    @DisplayName("the keytab of a bound connection that is not base64: the same 400, never handed to the run")
    void aKeytabThatIsNotBase64IsANamedRefusal() {
        Map<String, String> labels = new java.util.HashMap<>(BOUND);
        labels.put(LowCodeCredentials.SECRET_KEYTAB_LABEL, "true");
        written("keytab", labels);
        assertThatThrownBy(() -> this.lowCodeSecrets.boundSecretData(this.tenant, job("keytab"), "keytab", "db.example:5432").block())
                .satisfies(LowCodeSecretsTest::saysToEncode);
    }

    private static void saysToEncode(Throwable refusal) {
        assertThat(refusal).isInstanceOf(InternalException.class).hasMessageContaining("CONNECTION_SECRET")
                .hasMessageContaining("is not base64")
                .hasMessageContaining("replace its value in the console, which encodes it")
                .hasMessageContaining("or write it in base64 through the API")
                .hasMessageNotContaining("clear-text-password");
    }

    @Test
    @DisplayName("the identity does not have /secret/read: 400 LOWCODE_SECRET, and the secret is not even opened")
    void notGrantedIsRefusedWithoutOpening() {
        grant("pg-1", false);
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, job("pg-1"), new JobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("LOWCODE_SECRET");
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(any(), any());
    }

    @Test
    @DisplayName("a BUCKET secret (bucket label) is never handed over by this path")
    void bucketSecretIsRefused() {
        grant("key-s3", true);
        Mockito.when(this.secrets.findSecretById(any(), eq("key-s3")))
                .thenReturn(Mono.just(secret("key-s3", "x", Map.of(LowCodeCredentials.SECRET_BUCKET_LABEL, "b1", LowCodeCredentials.PROJECT_LABEL, "project", LowCodeCredentials.SECRET_HOST_LABEL, "db.example:5432"))));
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, job("key-s3"), new JobRun()).block())
                .hasMessageContaining("LOWCODE_SECRET");
    }

    @Test
    @DisplayName("a keytab (kerberos-keytab label) never goes out as LOWCODE_SECRET; the keytab path hands over only keytabs")
    void keytabNeverReachesTheMainContainer() {
        grant("keytab", true);
        Map<String, String> keytab = Map.of(LowCodeCredentials.PROJECT_LABEL, "project", LowCodeCredentials.SECRET_HOST_LABEL,
                "db.example:5432", LowCodeCredentials.SECRET_KEYTAB_LABEL, "true");
        Mockito.when(this.secrets.findSecretById(any(), eq("keytab"))).thenReturn(Mono.just(secret("keytab", "x", keytab)));
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, job("keytab"), new JobRun()).block())
                .hasMessageContaining("LOWCODE_SECRET");
        assertThat(this.lowCodeSecrets.boundSecretData(this.tenant, job("keytab"), "keytab", "db.example:5432").block())
                .isEqualTo(Base64.getEncoder().encodeToString("x".getBytes(StandardCharsets.UTF_8)));

        grant("pg-1", true);
        Mockito.when(this.secrets.findSecretById(any(), eq("pg-1"))).thenReturn(Mono.just(secret("pg-1", "test-password", BOUND)));
        assertThatThrownBy(() -> this.lowCodeSecrets.boundSecretData(this.tenant, job("pg-1"), "pg-1", "db.example:5432").block())
                .as("a password is not a keytab").hasMessageContaining("LOWCODE_SECRET");
    }

    @Test
    @DisplayName("never to a device's cluster; and the run's FROZEN definition takes precedence over the job's")
    void deviceRefusedAndFrozenDefinitionWins() {
        JobRun onDevice = new JobRun();
        onDevice.setDeviceId("device");
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, job("pg-1"), onDevice).block())
                .hasMessageContaining("LOWCODE_SECRET");

        grant("frozen", true);
        Mockito.when(this.secrets.findSecretById(any(), eq("frozen"))).thenReturn(Mono.just(secret("frozen", "v", BOUND)));
        JobRun frozen = new JobRun();
        frozen.setMetadata(new Metadata());
        frozen.getMetadata().set(LowCodeCredentials.RUN_DEFINITION, DAG.formatted("frozen"));
        assertThat(this.lowCodeSecrets.resolve(this.tenant, job("courant"), frozen).block().env()).containsOnlyKeys("LOWCODE_SECRET_FROZEN");
    }

    @Test
    @DisplayName("review of 2026-10-02 (3): without the label of the job's project, or with another project, refused — the identity's permission is not enough")
    void projectLabelIsRequired() {
        grant("pg-1", true);
        for (Map<String, String> labels : java.util.List.of(
                Map.of(LowCodeCredentials.SECRET_HOST_LABEL, "db.example:5432"),
                Map.of(LowCodeCredentials.PROJECT_LABEL, "other-project", LowCodeCredentials.SECRET_HOST_LABEL, "db.example:5432"))) {
            Mockito.when(this.secrets.findSecretById(any(), eq("pg-1"))).thenReturn(Mono.just(secret("pg-1", "x", labels)));
            assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, job("pg-1"), new JobRun()).block())
                    .as(labels.toString()).hasMessageContaining("LOWCODE_SECRET");
        }
    }

    @Test
    @DisplayName("review of 2026-10-02 (2): the secret is bound to ITS destination; a DAG that targets another host does not receive it")
    void hostLabelMustMatchTheFrozenDestination() {
        grant("pg-1", true);
        Mockito.when(this.secrets.findSecretById(any(), eq("pg-1")))
                .thenReturn(Mono.just(secret("pg-1", "x", Map.of(LowCodeCredentials.PROJECT_LABEL, "project", LowCodeCredentials.SECRET_HOST_LABEL, "base-legitime:5432"))));
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, job("pg-1"), new JobRun()).block())
                .hasMessageContaining("LOWCODE_SECRET");

        // The same secret to two destinations: refused, we do not choose.
        Job twoHosts = job("pg-1");
        ((LowCodeOptions) twoHosts.getOptions()).setDefinition(JsonMapper.builder().build().readTree("""
                {"id": "dag", "tasks": [
                  {"id": "a", "type": "read", "params": {"type": "sql", "connector": {"type": "sql"}, "object": {"type": "jdbc",
                    "url": "postgresql://db.example", "port": "5432", "db": "d", "table": "t", "user": "u", "password": "${secret:pg-1}"}}},
                  {"id": "b", "type": "read", "params": {"type": "sql", "connector": {"type": "sql"}, "object": {"type": "jdbc",
                    "url": "postgresql://elsewhere", "port": "5432", "db": "d", "table": "t", "user": "u", "password": "${secret:pg-1}"}}}]}"""));
        Mockito.when(this.secrets.findSecretById(any(), eq("pg-1"))).thenReturn(Mono.just(secret("pg-1", "x", BOUND)));
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, twoHosts, new JobRun()).block())
                .hasMessageContaining("LOWCODE_SECRET");
    }

    @Test
    @DisplayName("empty identity: refused without querying anything; more than 16 secrets: refused")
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
    @DisplayName("the LAUNCHER plays no part in the decision: only the assignments of the identity (client principal) are consulted")
    void launcherHasNoInfluence() {
        grant("pg-1", true);
        Mockito.when(this.secrets.findSecretById(any(), eq("pg-1"))).thenReturn(Mono.just(secret("pg-1", "v", BOUND)));
        this.lowCodeSecrets.resolve(this.tenant, job("pg-1"), new JobRun()).block();
        Mockito.verify(this.rbac).hasPermission(eq(this.tenant), any(Scope.class), eq("client"), eq("identity"));
        Mockito.verify(this.rbac, Mockito.never()).hasPermission(any(), any(Scope.class));
        Mockito.verify(this.rbac, Mockito.never()).hasPermission(any(), any(), any(String.class));
    }

    // --- ADR 0114, lot K2 (PR 3): the key of a Kerberos identity ---------------------------------------------------------

    private static Map<String, String> kerberosLabels(String kind, String realm) {
        Map<String, String> labels = new java.util.LinkedHashMap<>();
        labels.put(LowCodeCredentials.PROJECT_LABEL, "project");
        labels.put(kind, "true");
        labels.put(LowCodeCredentials.SECRET_REALM_LABEL, realm);
        return labels;
    }

    @Test
    @DisplayName("K2: an identity's key — the JOB identity reads the secret, project, label of ITS source and of its realm; value in base64")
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
                .as("the base64, decoded by the kinit script only").isEqualTo(Base64.getEncoder().encodeToString("s3cr3t".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    @DisplayName("K2 (review of #941, no. 1): editor without /secret/read — the job's identity does not have the permission: run refused, the secret is not even opened")
    void editorWithoutSecretReadCannotUseAnotherOnesKeytab() {
        grant("kt-alice", false);
        assertThatThrownBy(() -> this.lowCodeSecrets.kerberosSecret(this.tenant, job("kt-alice"), "kt-alice", "keytab", "AD.ACME.FR").block())
                .isInstanceOf(InternalException.class).hasMessageContaining("LOWCODE_SECRET").hasMessageContaining("Kerberos identity");
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(any(), any());
    }

    @Test
    @DisplayName("K2: labels re-read at launch — other project, other realm, other source, both labels, bucket or HELD secret: refused")
    void identityKeyLabelsAreReadAgainAtLaunch() {
        grant("k", true);
        List<Map<String, String>> refused = new java.util.ArrayList<>();
        Map<String, String> otherProject = kerberosLabels(LowCodeCredentials.SECRET_KEYTAB_LABEL, "AD.ACME.FR");
        otherProject.put(LowCodeCredentials.PROJECT_LABEL, "other");
        refused.add(otherProject);
        refused.add(kerberosLabels(LowCodeCredentials.SECRET_KEYTAB_LABEL, "OTHER.FR"));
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
    @DisplayName("K2 (gap no. 3 of #941): an identity's password NEVER goes out as LOWCODE_SECRET_* nor through the binary path, even with lowcode-host")
    void identityPasswordNeverReachesTheMainContainer() {
        grant("pw", true);
        Map<String, String> labels = kerberosLabels(LowCodeCredentials.SECRET_PASSWORD_LABEL, "AD.ACME.FR");
        labels.put(LowCodeCredentials.SECRET_HOST_LABEL, "db.example:5432");
        Mockito.when(this.secrets.findSecretById(any(), eq("pw"))).thenReturn(Mono.just(secret("pw", "s3cr3t", labels)));
        assertThatThrownBy(() -> this.lowCodeSecrets.resolve(this.tenant, job("pw"), new JobRun()).block()).hasMessageContaining("LOWCODE_SECRET");
        assertThatThrownBy(() -> this.lowCodeSecrets.boundSecret(this.tenant, job("pw"), "pw", "db.example:5432", () -> new IllegalStateException("refusal")).block())
                .hasMessageContaining("refusal");
        assertThatThrownBy(() -> this.lowCodeSecrets.boundSecretData(this.tenant, job("pw"), "pw", "db.example:5432").block())
                .hasMessageContaining("LOWCODE_SECRET");
    }
}
