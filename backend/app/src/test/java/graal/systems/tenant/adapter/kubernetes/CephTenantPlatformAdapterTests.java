package graal.systems.tenant.adapter.kubernetes;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.config.PlatformDefaultConfig;
import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.twonote.rgwadmin4j.RgwAdmin;
import org.twonote.rgwadmin4j.impl.RgwAdminException;
import org.twonote.rgwadmin4j.model.S3Credential;
import org.twonote.rgwadmin4j.model.User;
import software.amazon.awssdk.services.s3.S3AsyncClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Le stockage objet d'un locataire sur Ceph.
 *
 * <p>Ce test-ci remplace un {@code @Test} dont le corps était <strong>entièrement commenté</strong>
 * — du JUnit 4 dans un module JUnit 5, qui ne s'exécutait donc même pas. L'adaptateur de dev et de
 * prod n'avait, autrement dit, aucune couverture ; et c'est le premier appel qui part après un
 * déploiement ({@code POST /tenants}).
 *
 * <p>Il ne parle pas à un vrai RGW : il simule {@code RgwAdmin} par la couture
 * {@code rgwAdmin(endpoint)} et le client S3 par {@code s3Client(metadata, prefix)}. Ce qu'il
 * prouve est donc la <strong>logique</strong> de l'adaptateur, pas le dialecte du RGW. La première
 * création de locataire sur {@code dev} reste la mesure qui compte.
 */
class CephTenantPlatformAdapterTests {

    private RgwAdmin rgw;
    private S3AsyncClient s3;
    private TenantSecretStore coffre;
    private Map<String, String> defauts;
    private List<String> endpointsVus;
    private CephTenantPlatformAdapter adapter;

    @BeforeEach
    void before() {
        this.rgw = mock(RgwAdmin.class);
        this.s3 = mock(S3AsyncClient.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        this.coffre = mock(TenantSecretStore.class);
        this.defauts = new HashMap<>();
        this.defauts.put("libraries-blob-storage-endpoint-internal", "http://10.0.40.1");
        this.defauts.put("projects-blob-storage-endpoint-internal", "http://10.0.40.1");
        this.defauts.put("datalake-blob-storage-endpoint-internal", "http://10.0.40.1");
        this.endpointsVus = new ArrayList<>();

        PlatformDefaultConfig config = new PlatformDefaultConfig();
        config.setMetadatas(this.defauts);

        this.adapter = new CephTenantPlatformAdapter(this.coffre, config) {
            @Override
            RgwAdmin rgwAdmin(String endpoint) {
                CephTenantPlatformAdapterTests.this.endpointsVus.add(endpoint);
                return CephTenantPlatformAdapterTests.this.rgw;
            }

            @Override
            public S3AsyncClient s3Client(Metadata metadata, String prefix) {
                return CephTenantPlatformAdapterTests.this.s3;
            }

            @Override
            void verifierAcces(Tenant tenant, String bucket, S3AsyncClient commeLocataire) {
                // La preuve est éprouvée par son propre test, plus bas ; ici on ne veut pas d'un
                // HeadBucket sur un mock profond.
            }
        };
        ReflectionTestUtils.setField(this.adapter, "adminAccessKey", "cle-admin");
        ReflectionTestUtils.setField(this.adapter, "adminSecretKey", "secret-admin");
    }

    private static Tenant tenant() {
        Tenant t = new Tenant();
        t.setId("energie-demo");
        t.setName("Energie Demo");
        return t;
    }

    private static User utilisateurAvecCle(String access, String secret) {
        S3Credential credential = new S3Credential();
        ReflectionTestUtils.setField(credential, "accessKey", access);
        ReflectionTestUtils.setField(credential, "secretKey", secret);
        User user = new User();
        ReflectionTestUtils.setField(user, "s3Credentials", List.of(credential));
        return user;
    }

    @Test
    @DisplayName("client S3 d'un locataire sans identifiants de stockage : 400 TENANT_CONFIGURATION_ERROR, pas une NPE (2026-10-03)")
    void aTenantWithoutStorageCredentialsIsNamed() {
        CephTenantPlatformAdapter real = new CephTenantPlatformAdapter(this.coffre, new PlatformDefaultConfig());
        assertThatThrownBy(() -> real.s3Client(new Metadata(), "libraries"))
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("TENANT_CONFIGURATION_ERROR");
    }

    @Test
    @DisplayName("l'endpoint absent est NOMMÉ, au lieu d'appeler l'URL littérale « null/admin »")
    void aMissingEndpointIsNamed() {
        this.defauts.clear();

        // `InternalException` NUE, pas emballee : c'est ce qui fait un 400 qui NOMME le defaut
        // plutot qu'un 500 `UNKNOWN`.
        assertThatThrownBy(() -> this.adapter.createTenantResources(tenant()).block())
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("TENANT_CONFIGURATION_ERROR");
        // Le point qui compte : on n'a JAMAIS construit de client d'administration.
        assertThat(this.endpointsVus).isEmpty();
    }

    @Test
    @DisplayName("les deux buckets sont créés, et les identifiants sont SCELLÉS, jamais en clair")
    void bothBucketsAreCreatedAndCredentialsSealed() {
        when(this.rgw.createUser(anyString(), any())).thenReturn(utilisateurAvecCle("AK", "SK"));

        Tenant cree = this.adapter.createTenantResources(tenant()).block();

        assertThat(cree).isNotNull();
        assertThat(cree.getMetadata().any())
                .containsEntry("libraries-blob-storage-bucket", "energie-demo-libraries")
                .containsEntry("projects-blob-storage-bucket", "energie-demo-projects");
        // Scellé par le port (ADR 0015), pour les deux préfixes et les deux valeurs.
        verify(this.coffre).sealInto(cree, "libraries-blob-storage-access-id", "AK");
        verify(this.coffre).sealInto(cree, "libraries-blob-storage-access-secret", "SK");
        verify(this.coffre).sealInto(cree, "projects-blob-storage-access-id", "AK");
        verify(this.coffre).sealInto(cree, "projects-blob-storage-access-secret", "SK");
    }

    @Test
    @DisplayName("un utilisateur qui existe déjà est RELU, pas recréé")
    void anExistingUserIsReRead() {
        when(this.rgw.createUser(anyString(), any())).thenThrow(new RgwAdminException(409, "UserAlreadyExists"));
        when(this.rgw.getUserInfo("energie-demo")).thenReturn(Optional.of(utilisateurAvecCle("AK2", "SK2")));

        Tenant cree = this.adapter.createTenantResources(tenant()).block();

        assertThat(cree).isNotNull();
        verify(this.coffre).sealInto(cree, "libraries-blob-storage-access-id", "AK2");
    }

    @Test
    @DisplayName("« existe déjà » puis introuvable : erreur NOMMÉE, pas un NoSuchElementException")
    void anExistingUserThatCannotBeReadIsNamed() {
        when(this.rgw.createUser(anyString(), any())).thenThrow(new RgwAdminException(409, "UserAlreadyExists"));
        when(this.rgw.getUserInfo("energie-demo")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> this.adapter.createTenantResources(tenant()).block())
                .isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("un utilisateur SANS clé S3 : erreur nommée, pas un IndexOutOfBoundsException")
    void aUserWithoutAnS3KeyIsNamed() {
        User sansCle = new User();
        ReflectionTestUtils.setField(sansCle, "s3Credentials", List.of());
        when(this.rgw.createUser(anyString(), any())).thenReturn(sansCle);

        assertThatThrownBy(() -> this.adapter.createTenantResources(tenant()).block())
                .isInstanceOf(InternalException.class);
        verify(this.coffre, never()).sealInto(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("la suppression retire les TROIS buckets (lac compris) ET l'utilisateur RGW, qui survivait")
    void deletionRemovesTheUserToo() {
        this.adapter.deleteTenantResources(tenant()).block();

        verify(this.rgw).removeBucket("energie-demo-libraries");
        verify(this.rgw).removeBucket("energie-demo-projects");
        verify(this.rgw).removeBucket("energie-demo-datalake");
        // Le défaut : l'utilisateur restait, avec des clés S3 valides.
        verify(this.rgw).removeUser("energie-demo");
    }

    @Test
    @DisplayName("un bucket déjà absent n'empêche pas de retirer l'utilisateur (idempotence)")
    void anAlreadyAbsentBucketDoesNotStopTheUserRemoval() {
        org.mockito.Mockito.doThrow(new RgwAdminException(404, "NoSuchBucket"))
                .when(this.rgw).removeBucket(anyString());

        this.adapter.deleteTenantResources(tenant()).block();

        verify(this.rgw).removeUser("energie-demo");
    }

    @Test
    @DisplayName("la preuve : un HeadBucket refusé fait ÉCHOUER la création, au lieu de la laisser passer")
    void aRefusedHeadBucketFailsTheCreation() {
        // On reprend l'adaptateur SANS neutraliser `verifierAcces` : c'est lui qu'on éprouve.
        PlatformDefaultConfig config = new PlatformDefaultConfig();
        config.setMetadatas(this.defauts);
        CephTenantPlatformAdapter reel = new CephTenantPlatformAdapter(this.coffre, config);
        S3AsyncClient refuse = mock(S3AsyncClient.class);
        when(refuse.headBucket(any(software.amazon.awssdk.services.s3.model.HeadBucketRequest.class)))
                .thenThrow(new RuntimeException("403 Forbidden"));

        assertThatThrownBy(() -> reel.verifierAcces(tenant(), "energie-demo-libraries", refuse))
                .isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("reprovisionnement : un bucket déjà AU locataire est gardé ; celui d'un AUTRE propriétaire est refusé, nommé")
    void anOwnBucketIsKeptAForeignOneIsRefused() {
        CephTenantPlatformAdapter real = new CephTenantPlatformAdapter(this.coffre, new PlatformDefaultConfig());
        S3AsyncClient client = mock(S3AsyncClient.class);
        software.amazon.awssdk.services.s3.model.CreateBucketRequest request =
                software.amazon.awssdk.services.s3.model.CreateBucketRequest.builder().bucket("energie-demo-libraries").build();

        when(client.createBucket(request)).thenReturn(java.util.concurrent.CompletableFuture.failedFuture(
                software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException.builder().message("owned").build()));
        real.createBucketIfAbsent(client, request);

        when(client.createBucket(request)).thenReturn(java.util.concurrent.CompletableFuture.failedFuture(
                software.amazon.awssdk.services.s3.model.BucketAlreadyExistsException.builder().message("taken").build()));
        assertThatThrownBy(() -> real.createBucketIfAbsent(client, request))
                .isInstanceOf(graal.systems.core.InternalException.class)
                .hasMessageContaining("energie-demo-libraries").hasMessageContaining("another owner");
    }

    @Test
    @DisplayName("reprovisionnement : au second appel, NI création d'utilisateur NI génération de clé (clés en place acceptées)")
    void aSecondCallTouchesNoUserNorKey() {
        when(this.rgw.createUser(anyString(), any())).thenReturn(utilisateurAvecCle("AK", "SK"));
        Tenant t = tenant();

        this.adapter.createTenantResources(t).block();
        org.mockito.Mockito.verify(this.rgw, org.mockito.Mockito.times(3)).createUser(anyString(), any());

        // les clés sont dans les métadonnées et le HeadBucket signé passe (client S3 simulé) : rien ne bouge
        this.adapter.createTenantResources(t).block();
        org.mockito.Mockito.verify(this.rgw, org.mockito.Mockito.times(3)).createUser(anyString(), any());
        org.mockito.Mockito.verify(this.rgw, org.mockito.Mockito.never()).getUserInfo(anyString());
    }

    @Test
    @DisplayName("reprovisionnement : une panne pendant la vérification des clés échoue SANS toucher l'utilisateur")
    void anOutageNeverRotatesKeys() {
        Tenant t = tenant();
        t.setMetadata(new Metadata());
        t.getMetadata().set("libraries-blob-storage-access-id", "AK");
        t.getMetadata().set("libraries-blob-storage-access-secret", "SK");
        when(this.s3.headBucket(any(software.amazon.awssdk.services.s3.model.HeadBucketRequest.class)))
                .thenReturn(java.util.concurrent.CompletableFuture.failedFuture(new java.io.IOException("connexion refusée")));

        assertThatThrownBy(() -> this.adapter.createTenantResources(t).block()).hasMessageContaining("credentials check failed");
        org.mockito.Mockito.verify(this.rgw, org.mockito.Mockito.never()).createUser(anyString(), any());
    }

    // ── Le lac de données (2026-10-30) : RGW à état, client S3 RÉEL sur un port HTTP ─────────────────

    private static final String SALT = "0123456789abcdef0123456789abcdef";

    /** L'adaptateur de prod, sauf l'administration RGW, branchée sur le faux. */
    private static CephTenantPlatformAdapter onFake(FakeTenantRgw rgw, TenantSecretStore store) {
        PlatformDefaultConfig config = new PlatformDefaultConfig();
        Map<String, String> platform = new HashMap<>();
        for (String prefix : TenantBuckets.PREFIXES) {
            platform.put(prefix + "-blob-storage-type", "s3");
            platform.put(prefix + "-blob-storage-region", "us-east-1");
            platform.put(prefix + "-blob-storage-path-style-access", "true");
            platform.put(prefix + "-blob-storage-ssl", "false");
            platform.put(prefix + "-blob-storage-endpoint-internal", rgw.endpoint());
            platform.put(prefix + "-blob-storage-endpoint", rgw.endpoint());
        }
        config.setMetadatas(platform);
        CephTenantPlatformAdapter adapter = new CephTenantPlatformAdapter(store, config);
        adapter.init();
        adapter.setRgwAdmins(endpoint -> rgw.admin());
        return adapter;
    }

    /** Un locataire tel que le registre le rend : défauts de libraries/projects posés, secrets OUVERTS. */
    private static Tenant asRead(Tenant source, FakeTenantRgw rgw, graal.systems.core.secrets.EncryptedMetadataTenantSecretStore store) {
        Tenant t = tenant();
        t.setMetadata(new Metadata());
        if (source != null) {
            source.getMetadata().any().forEach((k, v) -> t.getMetadata().set(k,
                    v instanceof String text && store.isSealed(text) ? store.open(source, k, text) : v));
        }
        for (String prefix : List.of("libraries", "projects")) {
            Map<String, String> defaults = Map.of("type", "s3", "region", "us-east-1", "path-style-access", "true",
                    "ssl", "false", "endpoint-internal", rgw.endpoint(), "endpoint", rgw.endpoint());
            defaults.forEach((suffix, value) -> {
                if (t.getMetadata().any().get(prefix + "-blob-storage-" + suffix) == null) {
                    t.getMetadata().set(prefix + "-blob-storage-" + suffix, value);
                }
            });
        }
        return t;
    }

    /** Un locataire d'avant le lac : utilisateur RGW, deux buckets, clés en place (relues par le registre). */
    private static Tenant beforeTheLake(FakeTenantRgw rgw, graal.systems.core.secrets.EncryptedMetadataTenantSecretStore store) {
        rgw.user("energie-demo", "AK0", "SK0");
        rgw.buckets.put("energie-demo-libraries", "energie-demo");
        rgw.buckets.put("energie-demo-projects", "energie-demo");
        Tenant t = asRead(null, rgw, store);
        for (String prefix : List.of("libraries", "projects")) {
            t.getMetadata().set(prefix + "-blob-storage-access-id", "AK0");
            t.getMetadata().set(prefix + "-blob-storage-access-secret", "SK0");
            t.getMetadata().set(prefix + "-blob-storage-bucket", "energie-demo-" + prefix);
        }
        return t;
    }

    private static String opened(Tenant t, graal.systems.core.secrets.EncryptedMetadataTenantSecretStore store, String key) {
        Object v = t.getMetadata().any().get(key);
        return v instanceof String text && store.isSealed(text) ? store.open(t, key, text) : (v == null ? null : v.toString());
    }

    @Test
    @DisplayName("lac : un locataire NEUF reçoit <id>-datalake, sur le même utilisateur et la même clé, scellée, et ses réglages")
    void aNewTenantGetsItsDataLake() {
        var store = new graal.systems.core.secrets.EncryptedMetadataTenantSecretStore(SALT);
        try (FakeTenantRgw rgw = new FakeTenantRgw()) {
            Tenant t = onFake(rgw, store).createTenantResources(asRead(null, rgw, store)).block();

            assertThat(rgw.buckets).containsEntry("energie-demo-libraries", "energie-demo")
                    .containsEntry("energie-demo-projects", "energie-demo")
                    .containsEntry("energie-demo-datalake", "energie-demo");
            assertThat(rgw.generatedKeys).as("une seule clé pour les trois buckets").hasValue(1);
            assertThat(t.getMetadata().any())
                    .containsEntry("datalake-blob-storage-bucket", "energie-demo-datalake")
                    .containsEntry("datalake-blob-storage-type", "s3")
                    .containsEntry("datalake-blob-storage-region", "us-east-1")
                    .containsEntry("datalake-blob-storage-path-style-access", "true")
                    .containsEntry("datalake-blob-storage-endpoint-internal", rgw.endpoint());
            assertThat(t.getMetadata().any().get("datalake-blob-storage-access-secret").toString()).startsWith("enc:");
            assertThat(opened(t, store, "datalake-blob-storage-access-id")).isEqualTo(rgw.users.get("energie-demo").access());
            assertThat(graal.systems.core.TenantStorage.missing(t.getMetadata(), "datalake")).isNull();
        }
    }

    @Test
    @DisplayName("lac : le reprovisionnement l'AJOUTE à un locataire existant sans faire tourner aucune clé ; le second appel ne touche rien")
    void reprovisionAddsTheDataLakeThenTouchesNothing() {
        var store = new graal.systems.core.secrets.EncryptedMetadataTenantSecretStore(SALT);
        try (FakeTenantRgw rgw = new FakeTenantRgw()) {
            CephTenantPlatformAdapter adapter = onFake(rgw, store);
            Tenant t = adapter.createTenantResources(beforeTheLake(rgw, store)).block();

            assertThat(rgw.buckets).containsEntry("energie-demo-datalake", "energie-demo");
            assertThat(rgw.generatedKeys).as("aucune clé générée").hasValue(0);
            assertThat(rgw.users.get("energie-demo")).isEqualTo(new FakeTenantRgw.Key("AK0", "SK0"));
            assertThat(opened(t, store, "libraries-blob-storage-access-secret")).as("clé en place, inchangée").isEqualTo("SK0");
            assertThat(opened(t, store, "datalake-blob-storage-access-id")).isEqualTo("AK0");
            assertThat(opened(t, store, "datalake-blob-storage-access-secret")).isEqualTo("SK0");
            assertThat(rgw.adminCalls).as("seul le lac passe par l'administration (utilisateur relu)")
                    .containsExactly("createUser energie-demo", "getUserInfo energie-demo");

            // second appel : sur l'objet tel quel (clés scellées), puis relu par le registre (clés ouvertes)
            Map<String, Object> before = new HashMap<>();
            Tenant reread = asRead(t, rgw, store);
            reread.getMetadata().any().forEach(before::put);
            adapter.createTenantResources(t).block();
            Tenant again = adapter.createTenantResources(reread).block();
            assertThat(rgw.adminCalls).as("aucune administration au second appel").hasSize(2);
            assertThat(rgw.generatedKeys).hasValue(0);
            assertThat(rgw.buckets).hasSize(3);
            assertThat(again.getMetadata().any()).as("rien de réécrit").isEqualTo(before);
        }
    }

    @Test
    @DisplayName("lac posé à la main (dev) dont les clés MARCHENT : gardé tel quel, bucket, région et clés ; aucun <id>-datalake")
    void aWorkingHandSetDataLakeIsKept() {
        var store = new graal.systems.core.secrets.EncryptedMetadataTenantSecretStore(SALT);
        try (FakeTenantRgw rgw = new FakeTenantRgw()) {
            Tenant t = beforeTheLake(rgw, store);
            rgw.user("lac-partage", "AKL", "SKL");
            rgw.buckets.put("lac-commun", "lac-partage");
            Map<String, String> handSet = Map.of("datalake-blob-storage-type", "s3", "datalake-blob-storage-bucket", "lac-commun",
                    "datalake-blob-storage-access-id", "AKL", "datalake-blob-storage-access-secret", "SKL",
                    "datalake-blob-storage-region", "eu-west-1", "datalake-blob-storage-path-style-access", "true",
                    "datalake-blob-storage-endpoint-internal", rgw.endpoint());
            handSet.forEach(t.getMetadata()::set);

            Tenant after = onFake(rgw, store).createTenantResources(t).block();

            handSet.forEach((k, v) -> assertThat(after.getMetadata().any()).containsEntry(k, v));
            assertThat(rgw.buckets).doesNotContainKey("energie-demo-datalake");
            assertThat(rgw.adminCalls).isEmpty();
        }
    }

    @Test
    @DisplayName("lac posé à la main dont les clés sont REFUSÉES : recréé sur la plateforme (<id>-datalake), réglages de la plateforme")
    void aRefusedHandSetDataLakeIsRecreated() {
        var store = new graal.systems.core.secrets.EncryptedMetadataTenantSecretStore(SALT);
        try (FakeTenantRgw rgw = new FakeTenantRgw()) {
            Tenant t = beforeTheLake(rgw, store);
            Map.of("datalake-blob-storage-type", "s3", "datalake-blob-storage-bucket", "lac-perdu",
                    "datalake-blob-storage-access-id", "AK-INCONNUE", "datalake-blob-storage-access-secret", "x",
                    "datalake-blob-storage-region", "eu-west-1", "datalake-blob-storage-path-style-access", "true",
                    "datalake-blob-storage-endpoint-internal", rgw.endpoint()).forEach(t.getMetadata()::set);

            Tenant after = onFake(rgw, store).createTenantResources(t).block();

            assertThat(after.getMetadata().any()).containsEntry("datalake-blob-storage-bucket", "energie-demo-datalake")
                    .containsEntry("datalake-blob-storage-region", "us-east-1");
            assertThat(opened(after, store, "datalake-blob-storage-access-id")).isEqualTo("AK0");
            assertThat(rgw.buckets).containsEntry("energie-demo-datalake", "energie-demo");
            assertThat(rgw.generatedKeys).hasValue(0);
        }
    }

    @Test
    @DisplayName("lac : une PANNE de son endpoint fait échouer l'appel sans rien réécrire ni administrer")
    void anOutageOfTheDataLakeRewritesNothing() {
        var store = new graal.systems.core.secrets.EncryptedMetadataTenantSecretStore(SALT);
        try (FakeTenantRgw rgw = new FakeTenantRgw()) {
            FakeTenantRgw down = new FakeTenantRgw();
            String downEndpoint = down.endpoint();
            down.close();
            Tenant t = beforeTheLake(rgw, store);
            Map.of("datalake-blob-storage-type", "s3", "datalake-blob-storage-bucket", "lac-commun",
                    "datalake-blob-storage-access-id", "AKL", "datalake-blob-storage-access-secret", "SKL",
                    "datalake-blob-storage-region", "eu-west-1", "datalake-blob-storage-path-style-access", "true",
                    "datalake-blob-storage-endpoint-internal", downEndpoint).forEach(t.getMetadata()::set);

            assertThatThrownBy(() -> onFake(rgw, store).createTenantResources(t).block()).hasMessageContaining("credentials check failed");
            assertThat(t.getMetadata().any()).containsEntry("datalake-blob-storage-access-id", "AKL")
                    .containsEntry("datalake-blob-storage-bucket", "lac-commun");
            assertThat(rgw.adminCalls).isEmpty();
        }
    }

    @Test
    @DisplayName("lac d'un autre type que s3 : laissé tel quel, aucun bucket")
    void aDataLakeOfAnotherTypeIsLeftAlone() {
        var store = new graal.systems.core.secrets.EncryptedMetadataTenantSecretStore(SALT);
        try (FakeTenantRgw rgw = new FakeTenantRgw()) {
            Tenant t = beforeTheLake(rgw, store);
            t.getMetadata().set("datalake-blob-storage-type", "abfs");

            Tenant after = onFake(rgw, store).createTenantResources(t).block();

            assertThat(after.getMetadata().any()).containsEntry("datalake-blob-storage-type", "abfs")
                    .doesNotContainKey("datalake-blob-storage-bucket");
            assertThat(rgw.buckets).doesNotContainKey("energie-demo-datalake");
        }
    }
}
