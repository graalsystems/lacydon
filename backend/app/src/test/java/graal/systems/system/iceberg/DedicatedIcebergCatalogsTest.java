package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.DedicatedEngineCatalogAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Mono;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Le catalogue d'un Trino dédié : génération du secret (ligne absente à la création), comptes internes distincts. */
class DedicatedIcebergCatalogsTest {

    private IcebergOidcIssuer issuer;
    private DataWarehouseRepositoryAdapter repository;
    private DedicatedIcebergCatalogs catalogs;
    private Tenant tenant;

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    @BeforeEach
    void setUp() throws Exception {
        this.issuer = IcebergOidcIssuer.of("http://graal-api-svc.graal.svc/iceberg/oidc",
                IcebergOidcIssuerTest.vaultValue(IcebergOidcIssuerTest.p256()), Duration.ofMinutes(10)).orElseThrow();
        PolarisSettings settings = new PolarisSettings(PolarisSettings.Mode.REST, "http://polaris", "graal", "POLARIS", false,
                Duration.ofMinutes(5),
                new PolarisSettings.Storage("graal-iceberg", "", "http://rgw.public:7480", "http://rgw.local:7480", "us-east-1",
                        "arn:aws:iam:::role/graal-iceberg-tenant", "", "AK", "SK"), false, false);
        PolarisCatalog polaris = mock(PolarisCatalog.class);
        when(polaris.enabled()).thenReturn(true);
        when(polaris.rest()).thenReturn(true);
        when(polaris.issuer()).thenReturn(this.issuer);
        when(polaris.settings()).thenReturn(settings);
        IcebergCatalogs icebergs = mock(IcebergCatalogs.class);
        when(icebergs.apiUrl()).thenReturn("http://graal-api-svc.graal.svc:8080");
        this.repository = mock(DataWarehouseRepositoryAdapter.class);
        this.catalogs = new DedicatedIcebergCatalogs(provider(polaris), provider(icebergs), true, provider(this.repository), 8080);
        this.tenant = new Tenant();
        this.tenant.setId("acme");
    }

    @Test
    @DisplayName("moteur créé AVANT la ligne de l'entrepôt : génération 0, un catalogue est bien résolu")
    void resolveWithoutRowDefaultsToGenerationZero() {
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.empty());
        DedicatedEngineCatalogAdapter.Resolved resolved = this.catalogs.resolve(this.tenant, "dwh-1").block().orElseThrow();
        assertThat(resolved.credential()).endsWith(":" + this.issuer.engineSecret("acme", "dwh-1", 0));
        assertThat(resolved.writerPassword()).isNotBlank();
        assertThat(resolved.readerPassword()).isNotBlank();
    }

    @Test
    @DisplayName("rotation sur une ligne absente : résolu aussi (génération 0), pas de Mono vide")
    void rotateWithoutRowStillResolves() {
        when(this.repository.rotateEngineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.empty());
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.empty());
        assertThat(this.catalogs.rotate(this.tenant, "dwh-1").block()).isPresent();
        verify(this.repository).rotateEngineSecretGeneration(any(), eq("dwh-1"));
    }

    @Test
    @DisplayName("revue du 2026-11-11 : rotation conditionnelle — montée si la génération est encore l'attendue, sinon 409")
    void conditionalRotation() {
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.just(4));
        when(this.repository.rotateEngineSecretGenerationFrom(any(), eq("dwh-1"), eq(3))).thenReturn(Mono.just(4));
        assertThat(this.catalogs.rotate(this.tenant, "dwh-1", 3).block()).isPresent();
        when(this.repository.rotateEngineSecretGenerationFrom(any(), eq("dwh-1"), eq(2))).thenReturn(Mono.empty());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.catalogs.rotate(this.tenant, "dwh-1", 2).block())
                .isInstanceOf(graal.systems.core.ConflictException.class)
                .satisfies(e -> assertThat(((graal.systems.core.ConflictException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_ROTATION_IN_PROGRESS"));
        assertThat(this.catalogs.generation(this.tenant, "dwh-1").block()).isEqualTo(4);
    }

    @Test
    @DisplayName("la génération de la ligne entre dans le secret du moteur")
    void generationChangesTheEngineSecret() {
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.just(3));
        DedicatedEngineCatalogAdapter.Resolved resolved = this.catalogs.resolve(this.tenant, "dwh-1").block().orElseThrow();
        assertThat(resolved.credential()).endsWith(":" + this.issuer.engineSecret("acme", "dwh-1", 3));
        assertThat(this.issuer.engineSecret("acme", "dwh-1", 3)).isNotEqualTo(this.issuer.engineSecret("acme", "dwh-1", 0));
    }

    @Test
    @DisplayName("lecteur, écrivain et secret du moteur : trois valeurs distinctes, déterministes, propres à l'entrepôt")
    void internalPasswordsAreDistinct() {
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.just(0));
        String reader = this.issuer.engineReaderPassword("acme", "dwh-1", 0);
        String writer = this.issuer.engineWriterPassword("acme", "dwh-1", 0);
        assertThat(reader).isNotEqualTo(writer).isNotEqualTo(this.issuer.engineSecret("acme", "dwh-1", 0));
        assertThat(writer).isNotEqualTo(this.issuer.engineSecret("acme", "dwh-1", 0));
        assertThat(reader).isEqualTo(this.issuer.engineReaderPassword("acme", "dwh-1", 0));
        assertThat(reader).isNotEqualTo(this.issuer.engineReaderPassword("acme", "dwh-2", 0))
                .isNotEqualTo(this.issuer.engineReaderPassword("autre", "dwh-1", 0));
        assertThat(this.catalogs.readerPasswords(this.tenant, "dwh-1").block()).containsExactly(reader);
        assertThat(this.catalogs.readerUser()).isEqualTo("graal_reader");
    }

    @Test
    @DisplayName("ADR 0113, suite 2 : graal_writer et graal_reader suivent la génération ; la génération 0 garde le mot de passe d'avant (moteurs jamais tournés)")
    void accountPasswordsFollowTheGeneration() {
        assertThat(this.issuer.engineWriterPassword("acme", "dwh-1", 1)).isNotEqualTo(this.issuer.engineWriterPassword("acme", "dwh-1", 0))
                .isNotEqualTo(this.issuer.engineWriterPassword("acme", "dwh-1", 2));
        assertThat(this.issuer.engineReaderPassword("acme", "dwh-1", 1)).isNotEqualTo(this.issuer.engineReaderPassword("acme", "dwh-1", 0));
        // Génération 0 = message d'avant la suite 2 (dwhId seul) : un moteur jamais tourné garde son password.db.
        assertThat(IcebergOidcIssuer.generational("dwh-1", 0)).isEqualTo("dwh-1");
        assertThat(IcebergOidcIssuer.generational("dwh-1", 4)).isEqualTo("dwh-1\u00004");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> IcebergOidcIssuer.generational("dwh-1", -1))
                .isInstanceOf(IllegalArgumentException.class);

        // Le moteur résolu reçoit les comptes de SA génération.
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.just(3));
        DedicatedEngineCatalogAdapter.Resolved resolved = this.catalogs.resolve(this.tenant, "dwh-1").block().orElseThrow();
        assertThat(resolved.writerPassword()).isEqualTo(this.issuer.engineWriterPassword("acme", "dwh-1", 3));
        assertThat(resolved.readerPassword()).isEqualTo(this.issuer.engineReaderPassword("acme", "dwh-1", 3));
    }

    @Test
    @DisplayName("ADR 0113, suite 2 : graal-api relit la génération à CHAQUE connexion — courante d'abord, puis précédente et 0 ; après une rotation, la nouvelle d'abord")
    void candidatesAreReadFreshCurrentFirst() {
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.just(3));
        assertThat(this.catalogs.writerPasswords(this.tenant, "dwh-1").block()).containsExactly(
                this.issuer.engineWriterPassword("acme", "dwh-1", 3), this.issuer.engineWriterPassword("acme", "dwh-1", 2),
                this.issuer.engineWriterPassword("acme", "dwh-1", 0));
        // Une rotation fait monter la ligne : l'appel suivant relit la base, rien n'est gardé en mémoire.
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.just(4));
        assertThat(this.catalogs.readerPasswords(this.tenant, "dwh-1").block()).first()
                .isEqualTo(this.issuer.engineReaderPassword("acme", "dwh-1", 4));
        verify(this.repository, org.mockito.Mockito.times(2)).engineSecretGeneration(any(), eq("dwh-1"));
        // Génération 1 : courante puis 0, sans doublon ; ligne absente : 0 seule.
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.just(1));
        assertThat(this.catalogs.writerPasswords(this.tenant, "dwh-1").block()).hasSize(2);
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.empty());
        assertThat(this.catalogs.writerPasswords(this.tenant, "dwh-1").block())
                .containsExactly(this.issuer.engineWriterPassword("acme", "dwh-1", 0));
    }
}
