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
 * Revue de sécurité du 2026-10-02 : les droits de PATCH /secrets/{id} étaient vérifiés sur le secret
 * de l'URL, mais l'écriture visait l'id du patch — `replace /id` réécrivait un AUTRE secret, labels
 * compris (dont le label `bucket` qui fait remettre des clés S3 à un run).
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

    /** Aucun bucket connu : le refus des clés de bucket managé (SECRET_MANAGED) n'est pas l'objet de ce test. */
    private static graal.systems.system.adapter.BucketRepositoryAdapter noBucket() {
        graal.systems.system.adapter.BucketRepositoryAdapter buckets = Mockito.mock(graal.systems.system.adapter.BucketRepositoryAdapter.class);
        Mockito.when(buckets.findBucketByBucketId(Mockito.any(), Mockito.any())).thenReturn(reactor.core.publisher.Mono.empty());
        return buckets;
    }
    private final Tenant tenant = new Tenant();

    private static Secret mine() {
        Secret secret = new Secret();
        secret.setId("le-mien");
        secret.setName("mot de passe");
        secret.setData("dmFsZXVy");
        secret.setCreated(Instant.parse("2026-10-01T00:00:00Z"));
        secret.setLabels(Map.of(LowCodeCredentials.SECRET_BUCKET_LABEL, "b-mien", LowCodeCredentials.PROJECT_LABEL, "p-mien",
                LowCodeCredentials.SECRET_HOST_LABEL, "base:5432", "libre", "x"));
        return secret;
    }

    private Secret patched(String patch) {
        Secret old = mine();
        Secret patchedSecret = JsonUtils.applyPatch(MAPPER, JsonUtils.toJsonPatch(MAPPER.readTree(patch)), old, Secret.class);
        Mockito.when(this.rbac.doIfPermission(eq(this.tenant), eq("secret"), eq("le-mien"), any(), Mockito.<Mono<Secret>>any()))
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
    @DisplayName("PATCH replace /id : l'écriture vise toujours le secret vérifié, jamais l'id du patch")
    void idCannotBeRetargeted() {
        Secret written = patched("[{\"op\":\"replace\",\"path\":\"/id\",\"value\":\"le-secret-d-un-autre\"}]");
        assertThat(written.getId()).isEqualTo("le-mien");
        assertThat(written.getCreated()).isEqualTo(Instant.parse("2026-10-01T00:00:00Z"));
    }

    @Test
    @DisplayName("PATCH des labels : bucket et projet ne changent ni ne disparaissent ; les autres labels, si")
    void bindingLabelsAreImmutable() {
        Secret written = patched("[{\"op\":\"replace\",\"path\":\"/labels\",\"value\":{\"bucket\":\"b-autre\",\"lowcode-host\":\"evil.example:5432\",\"libre\":\"y\",\"nouveau\":\"z\"}}]");
        assertThat(written.getLabels())
                .containsEntry(LowCodeCredentials.SECRET_BUCKET_LABEL, "b-mien")
                .containsEntry(LowCodeCredentials.PROJECT_LABEL, "p-mien")
                .containsEntry(LowCodeCredentials.SECRET_HOST_LABEL, "base:5432")
                .containsEntry("libre", "y")
                .containsEntry("nouveau", "z");
    }

    private Secret toCreate(Map<String, String> labels) {
        Secret secret = new Secret();
        secret.setName("pg");
        secret.setData("dmFsZXVy");
        secret.setLabels(labels);
        return secret;
    }

    @Test
    @DisplayName("revue du 2026-10-02 (3, 16) : lowcode-host canonique à la création — FQDN ou IP, minuscules, port sans zéro de tête")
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
    @DisplayName("revue du 2026-10-02 (6) : rattacher un secret à un projet exige /project/edit sur ce projet, comme un bucket")
    void projectLabelRequiresProjectEdit() {
        Mockito.when(this.rbac.doIfPermission(eq(this.tenant), eq("project"), eq("p-1"), eq("/project/edit"), Mockito.<Mono<Secret>>any()))
                .thenReturn(Mono.error(new IllegalStateException("refusé : /project/edit")));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.manager.createSecret(this.tenant,
                        toCreate(Map.of(LowCodeCredentials.PROJECT_LABEL, "p-1", LowCodeCredentials.SECRET_HOST_LABEL, "db.example:5432"))).block())
                .hasMessageContaining("/project/edit");
        Mockito.verify(this.rbac).doIfPermission(eq(this.tenant), eq("project"), eq("p-1"), eq("/project/edit"), Mockito.<Mono<Secret>>any());
    }

    @Test
    @DisplayName("ADR 0114, K2 (PR 3, écart n° 2 de #941) : kerberos-password et kerberos-realm sont IMMUABLES — ni retirés, ni changés, ni ajoutés après coup")
    void kerberosIdentityLabelsAreImmutable() {
        Secret old = new Secret();
        old.setId("pw");
        old.setLabels(Map.of(LowCodeCredentials.PROJECT_LABEL, "p-mien", LowCodeCredentials.SECRET_PASSWORD_LABEL, "true",
                LowCodeCredentials.SECRET_REALM_LABEL, "AD.ACME.FR"));
        Secret patched = new Secret();
        patched.setLabels(Map.of(LowCodeCredentials.PROJECT_LABEL, "p-mien", LowCodeCredentials.SECRET_REALM_LABEL, "AUTRE.FR",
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
        assertThat(relabelled.getLabels()).as("un secret existant ne devient pas après coup le mot de passe d'une identité")
                .doesNotContainKeys(LowCodeCredentials.SECRET_PASSWORD_LABEL, LowCodeCredentials.SECRET_REALM_LABEL);
    }

    @Test
    @DisplayName("revue K2/K4 (mineur 6) : kerberos-keytab est IMMUABLE — un PATCH ne le retire pas (la keytab ne devient pas un secret ordinaire, remis en LOWCODE_SECRET_*), ni ne le change, ni ne l'ajoute")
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
