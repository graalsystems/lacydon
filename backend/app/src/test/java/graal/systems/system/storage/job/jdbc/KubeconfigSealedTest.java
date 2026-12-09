// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.storage.job.jdbc;

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.system.Device;
import graal.systems.system.Infrastructure;
import graal.systems.system.json.CoreJacksonConfigurer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.DefaultResourceLoader;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Dette 39 : le kubeconfig d'une infrastructure et d'un device est SCELLÉ en base (colonne
 * {@code target}), ouvert à la lecture ; une ligne d'avant, en clair, se lit encore.
 */
class KubeconfigSealedTest {

    private static final String KUBECONFIG = "base64:YXBpVmVyc2lvbjogdjEKY2x1c3RlcnM6IFtdCnVzZXJzOiBbe25hbWU6IGosIHVzZXI6IHt0b2tlbjogamV0b24tZHUtY2x1c3Rlcn19XQ==";

    private static ReplicaTestDatabase db;
    private static ObjectMapper mapper;
    private static ObjectProvider<TenantSecretStore> store;

    @BeforeAll
    static void migrate() throws Exception {
        db = ReplicaTestDatabase.create("kubeconfig_sealed");
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        mapper = builder.build();
        store = new StaticListableBeanFactory(Map.of("store",
                new EncryptedMetadataTenantSecretStore("sel-de-test-de-trente-deux-caracteres"))).getBeanProvider(TenantSecretStore.class);
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("t-kube");
        return tenant;
    }

    private static KubernetesTarget target() {
        KubernetesTarget target = new KubernetesTarget();
        target.setMode("kubeconfig");
        target.setContext("k3d");
        target.setKubeconfig(KUBECONFIG);
        return target;
    }

    @Test
    @DisplayName("infrastructure : kubeconfig scellé en base, rendu en clair au domaine ; une ligne en clair d'avant se lit")
    void infrastructureKubeconfigIsSealed() throws Exception {
        R2dbcInfrastructureRepositoryAdapterImpl adapter = new R2dbcInfrastructureRepositoryAdapterImpl(db.newDatabaseClient(), store, mapper);
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId(UUID.randomUUID().toString());
        infrastructure.setName("cluster");
        infrastructure.setType("private");
        infrastructure.setLocation("paris");
        infrastructure.setDescription("cluster de test");
        infrastructure.setCountry("FR");
        infrastructure.setTarget(target());
        infrastructure.setCreated(Instant.now());
        infrastructure.setUpdated(Instant.now());
        adapter.createInfrastructure(tenant(), infrastructure).block();
        assertThat(((KubernetesTarget) infrastructure.getTarget()).getKubeconfig()).as("l'objet de l'appelant reste en clair").isEqualTo(KUBECONFIG);

        String stored = column("select target from s_system.infrastructure where id = '" + infrastructure.getId() + "'");
        assertThat(stored).doesNotContain(KUBECONFIG).doesNotContain("amV0b24").contains("enc:v2:");

        Infrastructure read = adapter.findInfrastructureById(tenant(), infrastructure.getId()).block();
        assertThat(((KubernetesTarget) read.getTarget()).getKubeconfig()).isEqualTo(KUBECONFIG);

        // Une ligne écrite AVANT, en clair : lue telle quelle, scellée à la prochaine écriture.
        exec("update s_system.infrastructure set target = '{\"type\":\"kubernetes\",\"mode\":\"kubeconfig\",\"kubeconfig\":\"" + KUBECONFIG + "\"}' where id = '" + infrastructure.getId() + "'");
        Infrastructure legacy = adapter.findInfrastructureById(tenant(), infrastructure.getId()).block();
        assertThat(((KubernetesTarget) legacy.getTarget()).getKubeconfig()).isEqualTo(KUBECONFIG);
        adapter.updateInfrastructure(tenant(), legacy).block();
        assertThat(column("select target from s_system.infrastructure where id = '" + infrastructure.getId() + "'")).doesNotContain(KUBECONFIG);

        // Recopiée sur une autre ligne, la valeur scellée ne s'ouvre pas (clé liée à la ligne).
        assertThat(KubeconfigSealing.key("infrastructure", "a")).isNotEqualTo(KubeconfigSealing.key("infrastructure", "b"));
    }

    @Test
    @DisplayName("trusted (2026-10-24) : écrit et relu ; faux -> la cible relue est marquée non fiable ; une ligne d'avant la colonne vaut vrai")
    void trustedIsPersisted() throws Exception {
        R2dbcInfrastructureRepositoryAdapterImpl adapter = new R2dbcInfrastructureRepositoryAdapterImpl(db.newDatabaseClient(), store, mapper);
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId(UUID.randomUUID().toString());
        infrastructure.setName("cluster du locataire");
        infrastructure.setDescription("cluster du locataire");
        infrastructure.setType("private");
        infrastructure.setLocation("paris");
        infrastructure.setCountry("FR");
        infrastructure.setTarget(target());
        infrastructure.setCreated(Instant.now());
        infrastructure.setUpdated(Instant.now());
        infrastructure.setTrusted(false);
        adapter.createInfrastructure(tenant(), infrastructure).block();

        assertThat(column("select trusted::text from s_system.infrastructure where id = '" + infrastructure.getId() + "'")).isEqualTo("false");
        Infrastructure read = adapter.findInfrastructureById(tenant(), infrastructure.getId()).block();
        assertThat(read.isTrusted()).isFalse();
        assertThat(((KubernetesTarget) read.getTarget()).isUntrusted()).isTrue();
        assertThat(column("select target from s_system.infrastructure where id = '" + infrastructure.getId() + "'"))
                .as("le marqueur n'est pas sérialisé dans la cible").doesNotContain("untrusted");

        read.setTrusted(true);
        adapter.updateInfrastructure(tenant(), read).block();
        assertThat(adapter.findInfrastructureById(tenant(), infrastructure.getId()).block().isTrusted()).isTrue();

        // Une ligne insérée sans la colonne (comme avant la migration) prend le défaut : vrai.
        String legacy = UUID.randomUUID().toString();
        exec("insert into s_system.infrastructure(id, tenant_id, type, name, description, location, country, target, created, updated, locked) values ('"
                + legacy + "', 't-kube', 'private', 'ancienne', 'ancienne', 'paris', 'FR', '{\"type\":\"kubernetes\",\"mode\":\"in-cluster\"}', now(), now(), false)");
        assertThat(adapter.findInfrastructureById(tenant(), legacy).block().isTrusted()).isTrue();
    }

    @Test
    @DisplayName("device : kubeconfig scellé en base, rendu en clair au domaine")
    void deviceKubeconfigIsSealed() throws Exception {
        R2dbcDeviceRepositoryAdapterImpl adapter = new R2dbcDeviceRepositoryAdapterImpl(db.newDatabaseClient(), store, mapper);
        Device device = new Device();
        device.setId(UUID.randomUUID().toString());
        device.setName("appareil");
        if (java.security.Security.getProvider("BC") == null) {
            java.security.Security.addProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider());
        }
        java.security.KeyPair pair = graal.systems.system.CryptoUtils.getKeyPairGenerator(new java.security.SecureRandom()).generateKeyPair();
        device.setPublicKey(pair.getPublic());
        device.setPrivateKey(pair.getPrivate());
        device.setTarget(target());
        device.setCreated(Instant.now());
        device.setUpdated(Instant.now());
        adapter.createDevice(tenant(), device).block();

        assertThat(column("select target from s_system.device where id = '" + device.getId() + "'"))
                .doesNotContain(KUBECONFIG).contains("enc:v2:");
        Device read = adapter.findDeviceById(tenant(), device.getId()).block();
        assertThat(((KubernetesTarget) read.getTarget()).getKubeconfig()).isEqualTo(KUBECONFIG);
    }

    private static String column(String sql) throws Exception {
        try (Connection c = db.connections().open(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }

    private static void exec(String sql) throws Exception {
        try (Connection c = db.connections().open(); Statement s = c.createStatement()) {
            s.executeUpdate(sql);
        }
    }
}
