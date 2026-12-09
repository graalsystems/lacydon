// SPDX-License-Identifier: Apache-2.0
package graal.systems.tenant.adapter.kubernetes;

import graal.systems.common.config.PlatformDefaultConfig;
import graal.systems.core.InternalException;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Ce qui se prouve sans MinIO : le repli SeaweedFS ne se declenche que sur une reponse d'erreur, et l'endpoint absent est nomme. */
class MinioTenantPlatformAdapterTest {

    /** Les défauts de plateforme des trois stockages (graal-defaults.yml), sur un même endpoint. */
    static final Map<String, String> PLATFORM = Map.of(
            "libraries-blob-storage-endpoint-internal", "http://s3",
            "projects-blob-storage-endpoint-internal", "http://s3",
            "datalake-blob-storage-endpoint-internal", "http://s3",
            "datalake-blob-storage-endpoint", "http://s3",
            "datalake-blob-storage-region", "us-east-1",
            "datalake-blob-storage-path-style-access", "true",
            "datalake-blob-storage-ssl", "false");

    @Test
    void seule_une_reponse_d_erreur_de_l_api_d_administration_declenche_le_repli() {
        assertThat(MinioTenantPlatformAdapter.looksLikeMissingAdminApi(
                new RuntimeException("Request failed with response: <Error><Code>NoSuchBucket</Code></Error>"))).isTrue();
        assertThat(MinioTenantPlatformAdapter.looksLikeMissingAdminApi(new RuntimeException("Connection refused"))).isFalse();
        assertThat(MinioTenantPlatformAdapter.looksLikeMissingAdminApi(new RuntimeException((String) null))).isFalse();
    }

    @Test
    void un_endpoint_absent_est_une_erreur_de_configuration_nommee() {
        PlatformDefaultConfig config = new PlatformDefaultConfig();
        config.setMetadatas(Map.of("libraries-blob-storage-endpoint-internal", "http://seaweedfs:8333"));
        var adapter = new MinioTenantPlatformAdapter(new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef"), config);

        assertThat(adapter.endpointFor("libraries")).isEqualTo("http://seaweedfs:8333");
        assertThatThrownBy(() -> adapter.endpointFor("projects"))
                .isInstanceOf(InternalException.class)
                .hasMessageContaining("TENANT_CONFIGURATION_ERROR");
    }

    @Test
    void la_politique_borne_au_bucket() {
        String policy = MinioTenantPlatformAdapter.bucketPolicy("energie-demo-projects");
        assertThat(policy).contains("arn:aws:s3:::energie-demo-projects\"").contains("arn:aws:s3:::energie-demo-projects/*").doesNotContain("__REPLACE__");
    }

    @Test
    void reprovisionner_garde_les_cles_qui_marchent_et_ne_cree_que_les_manquantes() throws Exception {
        PlatformDefaultConfig config = new PlatformDefaultConfig();
        config.setMetadatas(PLATFORM);
        io.minio.MinioClient client = org.mockito.Mockito.mock(io.minio.MinioClient.class);
        org.mockito.Mockito.when(client.bucketExists(org.mockito.ArgumentMatchers.any())).thenReturn(true);
        java.util.List<String> created = new java.util.ArrayList<>();
        var adapter = new MinioTenantPlatformAdapter(new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef"), config) {
            @Override
            io.minio.MinioClient minioClient(String endpoint) {
                return client;
            }

            @Override
            boolean credentialsWork(String endpoint, String bucket, String accessKey, String secretKey) {
                return "AK-EN-PLACE".equals(accessKey);
            }

            @Override
            Credentials perTenantCredentials(graal.systems.core.Tenant tenant, String endpoint, String bucket) {
                created.add(bucket);
                return new Credentials("AK-NEUVE", "SK-NEUVE", true);
            }
        };
        graal.systems.core.Tenant tenant = new graal.systems.core.Tenant();
        tenant.setId("energie-demo");
        tenant.setMetadata(new graal.systems.core.Metadata());
        tenant.getMetadata().set("libraries-blob-storage-access-id", "AK-EN-PLACE");
        tenant.getMetadata().set("libraries-blob-storage-access-secret", "SK-EN-PLACE");

        adapter.createTenantResources(tenant).block();

        // les clés de « libraries » marchent : ni recréées, ni réécrites (un run en cours les détient)
        assertThat(created).containsExactly("energie-demo-projects", "energie-demo-datalake");
        assertThat(tenant.getMetadata().any().get("libraries-blob-storage-access-secret")).isEqualTo("SK-EN-PLACE");
        assertThat(tenant.getMetadata().any().get("libraries-blob-storage-bucket")).isEqualTo("energie-demo-libraries");
        // celles de « projects » manquaient : créées et scellées
        assertThat(tenant.getMetadata().any().get("projects-blob-storage-access-secret").toString()).startsWith("enc:v2:");
    }

    /**
     * Un faux MinIO à état (2026-10-04, signalé par graal-20 sur un vrai MinIO) : l'administration retient
     * le secret de chaque utilisateur, et un client signé ne voit le bucket que si son secret est le bon.
     * Le second appel ne crée NI utilisateur NI secret, que les clés lui arrivent scellées (objet déjà
     * provisionné) ou ouvertes (relu par le registre).
     */
    static final class FakeMinio {
        final java.util.Map<String, String> users = new java.util.HashMap<>();
        int addUser;
        final io.minio.admin.MinioAdminClient admin = org.mockito.Mockito.mock(io.minio.admin.MinioAdminClient.class);
        final io.minio.MinioClient platform = org.mockito.Mockito.mock(io.minio.MinioClient.class);

        FakeMinio() throws Exception {
            org.mockito.Mockito.when(this.admin.listUsers()).thenReturn(java.util.Map.of());
            org.mockito.Mockito.doAnswer(call -> {
                this.addUser++;
                this.users.put(call.getArgument(0), call.getArgument(2));
                return null;
            }).when(this.admin).addUser(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
            org.mockito.Mockito.when(this.platform.bucketExists(org.mockito.ArgumentMatchers.any())).thenReturn(true);
        }

        io.minio.MinioClient asTenant(String access, String secret) throws Exception {
            io.minio.MinioClient client = org.mockito.Mockito.mock(io.minio.MinioClient.class);
            org.mockito.Mockito.when(client.bucketExists(org.mockito.ArgumentMatchers.any())).thenReturn(secret.equals(this.users.get(access)));
            return client;
        }

        MinioTenantPlatformAdapter adapter(EncryptedMetadataTenantSecretStore store) {
            PlatformDefaultConfig config = new PlatformDefaultConfig();
            config.setMetadatas(PLATFORM);
            FakeMinio fake = this;
            return new MinioTenantPlatformAdapter(store, config) {
                @Override
                io.minio.MinioClient minioClient(String endpoint) {
                    return fake.platform;
                }

                @Override
                io.minio.admin.MinioAdminClient adminClient(String endpoint) {
                    return fake.admin;
                }

                @Override
                io.minio.MinioClient tenantClient(String endpoint, String accessKey, String secretKey) {
                    try {
                        return fake.asTenant(accessKey, secretKey);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
            };
        }
    }

    @Test
    void le_second_appel_ne_reecrit_aucun_utilisateur() throws Exception {
        EncryptedMetadataTenantSecretStore store = new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef");
        FakeMinio minio = new FakeMinio();
        MinioTenantPlatformAdapter adapter = minio.adapter(store);
        graal.systems.core.Tenant tenant = new graal.systems.core.Tenant();
        tenant.setId("energie-demo");
        tenant.setMetadata(new graal.systems.core.Metadata());

        adapter.createTenantResources(tenant).block();
        assertThat(minio.addUser).as("premier appel : un utilisateur par bucket, lac compris").isEqualTo(3);
        java.util.Map<String, String> secrets = new java.util.HashMap<>(minio.users);

        // second appel sur l'objet tel quel : ses clés sont SCELLÉES
        adapter.createTenantResources(tenant).block();
        assertThat(minio.addUser).as("second appel, clés scellées").isEqualTo(3);

        // troisième, comme le reprovisionnement : relu par le registre, clés OUVERTES
        graal.systems.core.Tenant reread = new graal.systems.core.Tenant();
        reread.setId("energie-demo");
        reread.setMetadata(new graal.systems.core.Metadata());
        tenant.getMetadata().any().forEach((k, v) -> reread.getMetadata().set(k,
                v instanceof String text && store.isSealed(text) ? store.open(tenant, k, text) : v));
        adapter.createTenantResources(reread).block();
        assertThat(minio.addUser).as("troisième appel, clés ouvertes").isEqualTo(3);
        assertThat(minio.users).as("aucun secret changé").isEqualTo(secrets);
    }

    @Test
    void des_cles_refusees_sont_recreees_mais_une_panne_ne_reecrit_rien() throws Exception {
        EncryptedMetadataTenantSecretStore store = new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef");
        FakeMinio minio = new FakeMinio();
        graal.systems.core.Tenant tenant = new graal.systems.core.Tenant();
        tenant.setId("energie-demo");
        tenant.setMetadata(new graal.systems.core.Metadata());
        tenant.getMetadata().set("libraries-blob-storage-access-id", "inconnu");
        tenant.getMetadata().set("libraries-blob-storage-access-secret", "faux");
        tenant.getMetadata().set("projects-blob-storage-access-id", "inconnu");
        tenant.getMetadata().set("projects-blob-storage-access-secret", "faux");

        minio.adapter(store).createTenantResources(tenant).block();
        assertThat(minio.addUser).as("refusées : recréées (et le lac, absent, créé)").isEqualTo(3);

        // panne réseau pendant la vérification : échec, et AUCUNE réécriture
        FakeMinio down = new FakeMinio();
        MinioTenantPlatformAdapter adapter = new MinioTenantPlatformAdapter(store, configFor()) {
            @Override
            io.minio.MinioClient minioClient(String endpoint) {
                return down.platform;
            }

            @Override
            io.minio.admin.MinioAdminClient adminClient(String endpoint) {
                return down.admin;
            }

            @Override
            io.minio.MinioClient tenantClient(String endpoint, String accessKey, String secretKey) {
                io.minio.MinioClient client = org.mockito.Mockito.mock(io.minio.MinioClient.class);
                try {
                    org.mockito.Mockito.when(client.bucketExists(org.mockito.ArgumentMatchers.any())).thenThrow(new java.io.IOException("connexion refusée"));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                return client;
            }
        };
        assertThatThrownBy(() -> adapter.createTenantResources(tenant).block()).hasMessageContaining("credentials check failed");
        assertThat(down.addUser).as("panne : rien réécrit").isZero();
    }

    private static PlatformDefaultConfig configFor() {
        PlatformDefaultConfig config = new PlatformDefaultConfig();
        config.setMetadatas(PLATFORM);
        return config;
    }

    // ── Le lac de données (2026-10-30) ─────────────────────────────────────────────────────────────

    /** Un locataire d'avant le lac : deux utilisateurs MinIO en place, leurs clés relues par le registre. */
    private static graal.systems.core.Tenant beforeTheLake(FakeMinio minio) {
        graal.systems.core.Tenant tenant = new graal.systems.core.Tenant();
        tenant.setId("energie-demo");
        tenant.setMetadata(new graal.systems.core.Metadata());
        for (String prefix : java.util.List.of("libraries", "projects")) {
            minio.users.put("energie-demo-" + prefix, "SECRET-" + prefix);
            tenant.getMetadata().set(prefix + "-blob-storage-access-id", "energie-demo-" + prefix);
            tenant.getMetadata().set(prefix + "-blob-storage-access-secret", "SECRET-" + prefix);
            tenant.getMetadata().set(prefix + "-blob-storage-bucket", "energie-demo-" + prefix);
        }
        return tenant;
    }

    @Test
    void reprovisionner_ajoute_le_lac_sans_toucher_aux_cles_en_place_puis_ne_touche_plus_rien() throws Exception {
        EncryptedMetadataTenantSecretStore store = new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef");
        FakeMinio minio = new FakeMinio();
        MinioTenantPlatformAdapter adapter = minio.adapter(store);
        graal.systems.core.Tenant tenant = beforeTheLake(minio);
        java.util.Map<String, String> secretsBefore = new java.util.HashMap<>(minio.users);

        adapter.createTenantResources(tenant).block();

        assertThat(minio.addUser).as("un seul utilisateur créé : celui du lac").isEqualTo(1);
        assertThat(minio.users).containsAllEntriesOf(secretsBefore).containsKey("energie-demo-datalake");
        assertThat(tenant.getMetadata().any())
                .containsEntry("libraries-blob-storage-access-secret", "SECRET-libraries")
                .containsEntry("datalake-blob-storage-bucket", "energie-demo-datalake")
                .containsEntry("datalake-blob-storage-type", "s3")
                .containsEntry("datalake-blob-storage-endpoint-internal", "http://s3")
                .containsEntry("datalake-blob-storage-region", "us-east-1");
        assertThat(tenant.getMetadata().any().get("datalake-blob-storage-access-secret").toString()).startsWith("enc:v2:");
        assertThat(graal.systems.core.TenantStorage.missing(tenant.getMetadata(), "datalake")).isNull();
        org.mockito.Mockito.verify(minio.admin).addCannedPolicy(org.mockito.ArgumentMatchers.eq("energie-demo-datalake-policy"),
                org.mockito.ArgumentMatchers.contains("arn:aws:s3:::energie-demo-datalake/*"));

        java.util.Map<String, String> secretsAfter = new java.util.HashMap<>(minio.users);
        java.util.Map<String, Object> metadataAfter = new java.util.HashMap<>(tenant.getMetadata().any());
        adapter.createTenantResources(tenant).block();
        assertThat(minio.addUser).as("second appel : rien").isEqualTo(1);
        assertThat(minio.users).isEqualTo(secretsAfter);
        assertThat(tenant.getMetadata().any()).isEqualTo(metadataAfter);
    }

    @Test
    void un_lac_pose_a_la_main_qui_marche_est_garde_tel_quel() throws Exception {
        EncryptedMetadataTenantSecretStore store = new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef");
        FakeMinio minio = new FakeMinio();
        graal.systems.core.Tenant tenant = beforeTheLake(minio);
        minio.users.put("lac-partage", "SECRET-lac");
        java.util.Map<String, String> handSet = Map.of("datalake-blob-storage-type", "s3",
                "datalake-blob-storage-bucket", "lac-commun",
                "datalake-blob-storage-access-id", "lac-partage", "datalake-blob-storage-access-secret", "SECRET-lac",
                "datalake-blob-storage-region", "eu-west-1", "datalake-blob-storage-endpoint-internal", "http://autre-s3");
        handSet.forEach(tenant.getMetadata()::set);

        minio.adapter(store).createTenantResources(tenant).block();

        handSet.forEach((k, v) -> assertThat(tenant.getMetadata().any()).containsEntry(k, v));
        assertThat(minio.addUser).isZero();
        org.mockito.Mockito.verify(minio.platform, org.mockito.Mockito.never()).makeBucket(org.mockito.ArgumentMatchers.any());
    }
}
