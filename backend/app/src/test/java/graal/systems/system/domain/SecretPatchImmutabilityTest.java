// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.rest.JsonUtils;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.adapter.SecretRepositoryAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Security review of 2026-10-02: the permissions of PATCH /secrets/{id} were checked on the secret
 * of the URL, but the write targeted the patch's id — `replace /id` rewrote ANOTHER secret, labels
 * included (among them the `bucket` label that gets S3 keys handed to a run).
 */
class SecretPatchImmutabilityTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final SecretRepositoryAdapter repository = Mockito.mock(SecretRepositoryAdapter.class);
    private final RbacService rbac = Mockito.mock(RbacService.class);
    private final TenantSecretStore store = Mockito.mock(TenantSecretStore.class);
    private final SearchOperationAdapter search = Mockito.mock(SearchOperationAdapter.class);
    private final graal.systems.system.adapter.BucketRepositoryAdapter buckets = noBucket();
    private final graal.systems.system.adapter.SecretStoreRepositoryAdapter noExternalStore = noExternalStore();
    private final SecretManager manager = new SecretManager(this.repository, new DefaultInstantFactory(),
            new TenantSecretValues(this.store, this.noExternalStore, java.util.List.of(), java.time.Duration.ofSeconds(5)),
            this.search, Mockito.mock(QuotaManagerInputPort.class), this.rbac, this.buckets);

    private static graal.systems.system.adapter.SecretStoreRepositoryAdapter noExternalStore() {
        graal.systems.system.adapter.SecretStoreRepositoryAdapter none = Mockito.mock(graal.systems.system.adapter.SecretStoreRepositoryAdapter.class);
        Mockito.when(none.findByTenant(Mockito.any())).thenReturn(reactor.core.publisher.Mono.empty());
        return none;
    }

    /** No known bucket: the refusal of managed bucket keys (SECRET_MANAGED) is not the subject of this test. */
    private static graal.systems.system.adapter.BucketRepositoryAdapter noBucket() {
        graal.systems.system.adapter.BucketRepositoryAdapter buckets = Mockito.mock(graal.systems.system.adapter.BucketRepositoryAdapter.class);
        Mockito.when(buckets.findBucketByBucketId(Mockito.any(), Mockito.any())).thenReturn(reactor.core.publisher.Mono.empty());
        return buckets;
    }
    private final Tenant tenant = new Tenant();

    private static Secret mine() {
        Secret secret = new Secret();
        secret.setId("mine");
        secret.setName("password");
        secret.setData("dmFsZXVy");
        secret.setCreated(Instant.parse("2026-10-01T00:00:00Z"));
        secret.setLabels(Map.of(LowCodeCredentials.SECRET_BUCKET_LABEL, "b-mien", LowCodeCredentials.PROJECT_LABEL, "p-mien",
                LowCodeCredentials.SECRET_HOST_LABEL, "base:5432", "libre", "x"));
        return secret;
    }

    private Secret patched(String patch) {
        Secret old = mine();
        Secret patchedSecret = JsonUtils.applyPatch(MAPPER, JsonUtils.toJsonPatch(MAPPER.readTree(patch)), old, Secret.class);
        Mockito.when(this.rbac.doIfPermission(eq(this.tenant), eq("secret"), eq("mine"), any(), Mockito.<Mono<Secret>>any()))
                .thenAnswer(a -> a.getArgument(4));
        Mockito.when(this.store.isSealed(any())).thenReturn(true);
        Mockito.when(this.search.update(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.repository.updateSecret(eq(this.tenant), any())).thenAnswer(a -> Mono.just(a.getArgument(1)));
        this.manager.updateSecret(this.tenant, old, patchedSecret).block();
        ArgumentCaptor<Secret> written = ArgumentCaptor.forClass(Secret.class);
        Mockito.verify(this.repository).updateSecret(eq(this.tenant), written.capture());
        return written.getValue();
    }

    @Test
    @DisplayName("PATCH replace /id: the write always targets the verified secret, never the id of the patch")
    void idCannotBeRetargeted() {
        Secret written = patched("[{\"op\":\"replace\",\"path\":\"/id\",\"value\":\"another-ones-secret\"}]");
        assertThat(written.getId()).isEqualTo("mine");
        assertThat(written.getCreated()).isEqualTo(Instant.parse("2026-10-01T00:00:00Z"));
    }

    @Test
    @DisplayName("PATCH of the labels: bucket and project neither change nor disappear; the other labels do")
    void bindingLabelsAreImmutable() {
        Secret written = patched("[{\"op\":\"replace\",\"path\":\"/labels\",\"value\":{\"bucket\":\"b-other\",\"lowcode-host\":\"evil.example:5432\",\"libre\":\"y\",\"new\":\"z\"}}]");
        assertThat(written.getLabels())
                .containsEntry(LowCodeCredentials.SECRET_BUCKET_LABEL, "b-mien")
                .containsEntry(LowCodeCredentials.PROJECT_LABEL, "p-mien")
                .containsEntry(LowCodeCredentials.SECRET_HOST_LABEL, "base:5432")
                .containsEntry("libre", "y")
                .containsEntry("new", "z");
    }

    private Secret toCreate(Map<String, String> labels) {
        Secret secret = new Secret();
        secret.setName("pg");
        secret.setData("dmFsZXVy");
        secret.setLabels(labels);
        return secret;
    }

    @Test
    @DisplayName("2026-10-02 review (3, 16): lowcode-host canonicalized at creation — FQDN or IP, lowercase, port without leading zero")
    void hostLabelMustBeCanonical() {
        for (String wrong : java.util.List.of("db:5432", "DB.example:5432", "db.example:05432", "db.example", "db.example:70000", "db.example:5432/x")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.manager.createSecret(this.tenant,
                            toCreate(Map.of(LowCodeCredentials.SECRET_HOST_LABEL, wrong))).block())
                    .as(wrong).hasMessageContaining("WRONG_TYPE_PARAMETER");
        }
        for (String ok : java.util.List.of("db.example:5432", "192.168.48.6:5432", "acct.blob.core.windows.net:443")) {
            assertThat(LowCodeCredentials.isCanonicalHost(ok)).as(ok).isTrue();
        }
    }

    @Test
    @DisplayName("2026-10-02 review (6): attaching a secret to a project requires /project/edit on that project, like a bucket")
    void projectLabelRequiresProjectEdit() {
        Mockito.when(this.rbac.doIfPermission(eq(this.tenant), eq("project"), eq("p-1"), eq("/project/edit"), Mockito.<Mono<Secret>>any()))
                .thenReturn(Mono.error(new IllegalStateException("refused: /project/edit")));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.manager.createSecret(this.tenant,
                        toCreate(Map.of(LowCodeCredentials.PROJECT_LABEL, "p-1", LowCodeCredentials.SECRET_HOST_LABEL, "db.example:5432"))).block())
                .hasMessageContaining("/project/edit");
        Mockito.verify(this.rbac).doIfPermission(eq(this.tenant), eq("project"), eq("p-1"), eq("/project/edit"), Mockito.<Mono<Secret>>any());
    }

    @Test
    @DisplayName("ADR 0114, K2 (PR 3, discrepancy no. 2 of #941): kerberos-password and kerberos-realm are IMMUTABLE — neither removed, changed, nor added afterwards")
    void kerberosIdentityLabelsAreImmutable() {
        Secret old = new Secret();
        old.setId("pw");
        old.setLabels(Map.of(LowCodeCredentials.PROJECT_LABEL, "p-mien", LowCodeCredentials.SECRET_PASSWORD_LABEL, "true",
                LowCodeCredentials.SECRET_REALM_LABEL, "AD.ACME.FR"));
        Secret patched = new Secret();
        patched.setLabels(Map.of(LowCodeCredentials.PROJECT_LABEL, "p-mien", LowCodeCredentials.SECRET_REALM_LABEL, "OTHER.FR",
                "libre", "y"));
        SecretManager.keepImmutable(old, patched);
        assertThat(patched.getLabels()).containsEntry(LowCodeCredentials.SECRET_PASSWORD_LABEL, "true")
                .containsEntry(LowCodeCredentials.SECRET_REALM_LABEL, "AD.ACME.FR").containsEntry("libre", "y");

        Secret plain = new Secret();
        plain.setId("pg");
        plain.setLabels(Map.of(LowCodeCredentials.PROJECT_LABEL, "p-mien"));
        Secret relabelled = new Secret();
        relabelled.setLabels(Map.of(LowCodeCredentials.PROJECT_LABEL, "p-mien", LowCodeCredentials.SECRET_PASSWORD_LABEL, "true",
                LowCodeCredentials.SECRET_REALM_LABEL, "AD.ACME.FR"));
        SecretManager.keepImmutable(plain, relabelled);
        assertThat(relabelled.getLabels()).as("an existing secret does not become an identity's password after the fact")
                .doesNotContainKeys(LowCodeCredentials.SECRET_PASSWORD_LABEL, LowCodeCredentials.SECRET_REALM_LABEL);
    }

    @Test
    @DisplayName("K2/K4 review (minor 6): kerberos-keytab is IMMUTABLE — a PATCH does not remove it (the keytab does not become an ordinary secret, handed out as LOWCODE_SECRET_*), nor change it, nor add it")
    void keytabLabelIsImmutable() {
        Secret old = new Secret();
        old.setId("kt");
        old.setLabels(Map.of(LowCodeCredentials.PROJECT_LABEL, "p-mien", LowCodeCredentials.SECRET_KEYTAB_LABEL, "true",
                LowCodeCredentials.SECRET_HOST_LABEL, "nn.lac.acme.fr"));
        Secret removed = new Secret();
        removed.setLabels(Map.of(LowCodeCredentials.PROJECT_LABEL, "p-mien", LowCodeCredentials.SECRET_HOST_LABEL, "nn.lac.acme.fr"));
        SecretManager.keepImmutable(old, removed);
        assertThat(removed.getLabels()).containsEntry(LowCodeCredentials.SECRET_KEYTAB_LABEL, "true");

        Secret changed = new Secret();
        changed.setLabels(Map.of(LowCodeCredentials.PROJECT_LABEL, "p-mien", LowCodeCredentials.SECRET_KEYTAB_LABEL, "false"));
        SecretManager.keepImmutable(old, changed);
        assertThat(changed.getLabels()).containsEntry(LowCodeCredentials.SECRET_KEYTAB_LABEL, "true");

        Secret plain = new Secret();
        plain.setId("pg");
        plain.setLabels(Map.of(LowCodeCredentials.PROJECT_LABEL, "p-mien"));
        Secret added = new Secret();
        added.setLabels(Map.of(LowCodeCredentials.PROJECT_LABEL, "p-mien", LowCodeCredentials.SECRET_KEYTAB_LABEL, "true"));
        SecretManager.keepImmutable(plain, added);
        assertThat(added.getLabels()).doesNotContainKey(LowCodeCredentials.SECRET_KEYTAB_LABEL);
    }
}
