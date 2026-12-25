package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.port.LakeAccessInputPort;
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

/** The catalog of a dedicated Trino: secret generation (row absent at creation), distinct internal accounts. */
class DedicatedIcebergCatalogsTest {

    private IcebergOidcIssuer issuer;
    private DataWarehouseRepositoryAdapter repository;
    private DedicatedIcebergCatalogs catalogs;
    private Tenant tenant;
    private LakeAccessInputPort lake;
    private java.util.function.Function<String, DedicatedIcebergCatalogs> withSetting;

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
        this.lake = mock(LakeAccessInputPort.class);
        this.withSetting = setting -> new DedicatedIcebergCatalogs(provider(polaris), provider(icebergs), true,
                provider(this.repository), 8080, provider(this.lake), setting);
        this.catalogs = this.withSetting.apply("auto");
        this.tenant = new Tenant();
        this.tenant.setId("acme");
    }

    @Test
    @DisplayName("engine created BEFORE the warehouse row: generation 0, a catalog is indeed resolved")
    void resolveWithoutRowDefaultsToGenerationZero() {
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.empty());
        DedicatedEngineCatalogAdapter.Resolved resolved = this.catalogs.resolve(this.tenant, "dwh-1").block().orElseThrow();
        assertThat(resolved.credential()).endsWith(":" + this.issuer.engineSecret("acme", "dwh-1", 0));
        assertThat(resolved.writerPassword()).isNotBlank();
        assertThat(resolved.readerPassword()).isNotBlank();
    }

    @Test
    @DisplayName("rotation on an absent row: resolved too (generation 0), no empty Mono")
    void rotateWithoutRowStillResolves() {
        when(this.repository.rotateEngineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.empty());
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.empty());
        assertThat(this.catalogs.rotate(this.tenant, "dwh-1").block()).isPresent();
        verify(this.repository).rotateEngineSecretGeneration(any(), eq("dwh-1"));
    }

    @Test
    @DisplayName("2026-11-11 review: conditional rotation — bumped if the generation is still the expected one, otherwise 409")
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
    @DisplayName("the row's generation goes into the engine's secret")
    void generationChangesTheEngineSecret() {
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.just(3));
        DedicatedEngineCatalogAdapter.Resolved resolved = this.catalogs.resolve(this.tenant, "dwh-1").block().orElseThrow();
        assertThat(resolved.credential()).endsWith(":" + this.issuer.engineSecret("acme", "dwh-1", 3));
        assertThat(this.issuer.engineSecret("acme", "dwh-1", 3)).isNotEqualTo(this.issuer.engineSecret("acme", "dwh-1", 0));
    }

    @Test
    @DisplayName("reader, writer and engine secret: three distinct, deterministic values, specific to the warehouse")
    void internalPasswordsAreDistinct() {
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.just(0));
        String reader = this.issuer.engineReaderPassword("acme", "dwh-1", 0);
        String writer = this.issuer.engineWriterPassword("acme", "dwh-1", 0);
        assertThat(reader).isNotEqualTo(writer).isNotEqualTo(this.issuer.engineSecret("acme", "dwh-1", 0));
        assertThat(writer).isNotEqualTo(this.issuer.engineSecret("acme", "dwh-1", 0));
        assertThat(reader).isEqualTo(this.issuer.engineReaderPassword("acme", "dwh-1", 0));
        assertThat(reader).isNotEqualTo(this.issuer.engineReaderPassword("acme", "dwh-2", 0))
                .isNotEqualTo(this.issuer.engineReaderPassword("other", "dwh-1", 0));
        assertThat(this.catalogs.readerPasswords(this.tenant, "dwh-1").block()).containsExactly(reader);
        assertThat(this.catalogs.readerUser()).isEqualTo("graal_reader");
    }

    @Test
    @DisplayName("ADR 0113, follow-up 2: graal_writer and graal_reader follow the generation; generation 0 keeps the previous password (engines never rotated)")
    void accountPasswordsFollowTheGeneration() {
        assertThat(this.issuer.engineWriterPassword("acme", "dwh-1", 1)).isNotEqualTo(this.issuer.engineWriterPassword("acme", "dwh-1", 0))
                .isNotEqualTo(this.issuer.engineWriterPassword("acme", "dwh-1", 2));
        assertThat(this.issuer.engineReaderPassword("acme", "dwh-1", 1)).isNotEqualTo(this.issuer.engineReaderPassword("acme", "dwh-1", 0));
        // Generation 0 = the message from before continuation 2 (dwhId alone): an engine never rotated keeps its
        // password.db.
        assertThat(IcebergOidcIssuer.generational("dwh-1", 0)).isEqualTo("dwh-1");
        assertThat(IcebergOidcIssuer.generational("dwh-1", 4)).isEqualTo("dwh-1\u00004");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> IcebergOidcIssuer.generational("dwh-1", -1))
                .isInstanceOf(IllegalArgumentException.class);

        // The resolved engine receives the accounts of ITS generation.
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.just(3));
        DedicatedEngineCatalogAdapter.Resolved resolved = this.catalogs.resolve(this.tenant, "dwh-1").block().orElseThrow();
        assertThat(resolved.writerPassword()).isEqualTo(this.issuer.engineWriterPassword("acme", "dwh-1", 3));
        assertThat(resolved.readerPassword()).isEqualTo(this.issuer.engineReaderPassword("acme", "dwh-1", 3));
    }

    @Test
    @DisplayName("ADR 0113, follow-up 2: graal-api rereads the generation at EVERY connection — current first, then previous and 0; after a rotation, the new one first")
    void candidatesAreReadFreshCurrentFirst() {
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.just(3));
        assertThat(this.catalogs.writerPasswords(this.tenant, "dwh-1").block()).containsExactly(
                this.issuer.engineWriterPassword("acme", "dwh-1", 3), this.issuer.engineWriterPassword("acme", "dwh-1", 2),
                this.issuer.engineWriterPassword("acme", "dwh-1", 0));
        // A rotation raises the row: the next call reads the database again, nothing is kept in memory.
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.just(4));
        assertThat(this.catalogs.readerPasswords(this.tenant, "dwh-1").block()).first()
                .isEqualTo(this.issuer.engineReaderPassword("acme", "dwh-1", 4));
        verify(this.repository, org.mockito.Mockito.times(2)).engineSecretGeneration(any(), eq("dwh-1"));
        // Generation 1: current then 0, without duplicate; row absent: 0 alone.
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.just(1));
        assertThat(this.catalogs.writerPasswords(this.tenant, "dwh-1").block()).hasSize(2);
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.empty());
        assertThat(this.catalogs.writerPasswords(this.tenant, "dwh-1").block())
                .containsExactly(this.issuer.engineWriterPassword("acme", "dwh-1", 0));
    }

    private DedicatedEngineCatalogAdapter.Decisions decisions(DedicatedIcebergCatalogs from) {
        return from.resolve(this.tenant, "dwh-1").block().orElseThrow().decisions();
    }

    @Test
    @DisplayName("ADR 0133: an engine asks before it reads once a module governs the lake, or always when the operator says so")
    void engineDecisionsFollowTheModuleOrTheSetting() {
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.just(3));
        assertThat(decisions(this.catalogs)).isNull();

        String url = "http://graal-api-svc.graal.svc:8080/api/v1/lake-decisions/acme/dwh-1";
        String key = this.issuer.engineDecisionKey("acme", "dwh-1", 3);
        assertThat(decisions(this.withSetting.apply("always"))).satisfies(d -> {
            assertThat(d.url()).isEqualTo(url);
            assertThat(d.key()).isEqualTo(key);
            assertThat(d.toString()).doesNotContain(key);
        });
        when(this.lake.isGoverned()).thenReturn(true);
        assertThat(decisions(this.catalogs).url()).isEqualTo(url);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.withSetting.apply("never"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("ADR 0133: the key of the decisions is that of the current or previous generation, and of no warehouse that is not")
    void decisionKeys() {
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.just(3));
        assertThat(this.catalogs.decisionKeys(this.tenant, "dwh-1").block()).containsExactly(
                this.issuer.engineDecisionKey("acme", "dwh-1", 3), this.issuer.engineDecisionKey("acme", "dwh-1", 2));
        // Not generation 0, unlike the accounts: no engine was ever started with this key before it existed.
        assertThat(this.issuer.engineDecisionKey("acme", "dwh-1", 3))
                .isNotEqualTo(this.issuer.engineDecisionKey("other", "dwh-1", 3))
                .isNotEqualTo(this.issuer.engineDecisionKey("acme", "dwh-2", 3))
                .isNotEqualTo(this.issuer.engineReaderPassword("acme", "dwh-1", 3))
                .isNotEqualTo(this.issuer.engineSecret("acme", "dwh-1", 3));
        when(this.repository.engineSecretGeneration(any(), eq("dwh-1"))).thenReturn(Mono.empty());
        assertThat(this.catalogs.decisionKeys(this.tenant, "dwh-1").block()).isEmpty();
    }
}
