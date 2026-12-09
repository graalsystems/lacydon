package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.common.SharedPublicUrlsUtils;
import graal.systems.core.Secret;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataWarehouse;
import graal.systems.system.Job;
import graal.systems.system.MariaDBOptions;
import graal.systems.system.PostgreSQLOptions;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.IdentityRepositoryAdapter;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.DeviceManagerInputPort;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.LibraryManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Le compte qu'un run {@code database-migration} reçoit (ADR 0100, addendum du 2026-11-12). Base GÉRÉE : le compte de
 * migration {@code graal_migrate}, dont le mot de passe vient du gestionnaire des entrepôts (qui contrôle l'IDENTITÉ du
 * job) — jamais {@code graal_ro} ni le secret compagnon de l'entrepôt, que le lanceur pourrait lire. Base EXTERNE : son
 * compte et son secret, comme avant.
 */
class DatabaseMigrationAccountTest {

    /** Valeurs factices composées à l'exécution : aucun littéral ressemblant à un secret dans git. */
    private static final String MIGRATION = String.join("", "mot", "De", "Migration", "Du", "Test");
    private static final String EXTERNAL = String.join("-", "mot", "externe", "du", "test");

    private SecretManagerInputPort secrets;
    private DataWarehouseManagerInputPort warehouses;
    private KubernetesJobSchedulerAdapter scheduler;

    @BeforeEach
    void before() {
        this.secrets = Mockito.mock(SecretManagerInputPort.class);
        this.warehouses = Mockito.mock(DataWarehouseManagerInputPort.class);
        this.scheduler = new KubernetesJobSchedulerAdapter(
                Mockito.mock(JobManagerInputPort.class), Mockito.mock(KubernetesClientFactory.class), new FreemarkerRenderer(Optional.empty()),
                Mockito.mock(KubernetesUtils.class), Mockito.mock(LibraryManagerInputPort.class),
                this.secrets, this.warehouses,
                Mockito.mock(InfrastructureManagerInputPort.class), Mockito.mock(DeviceManagerInputPort.class),
                Mockito.mock(IdentityRepositoryAdapter.class), Mockito.mock(InstanceTypeManagerInputPort.class),
                Mockito.mock(NamespaceUtils.class), Mockito.mock(SharedPublicUrlsUtils.class), Mockito.mock(NetworkUtils.class), new ObjectMapper());
        this.scheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());
    }

    private static DataWarehouse managed() {
        DataWarehouse dw = new DataWarehouse();
        dw.setId("dw-1");
        dw.setType("managed");
        dw.setUsername("graal_ro");
        dw.setPassword("secret-graal-ro");
        PostgreSQLOptions options = new PostgreSQLOptions();
        options.setHost("dw-x.ns.svc");
        options.setPort(5432);
        options.setDatabase("preuve");
        options.setSchema("public");
        dw.setOptions(options);
        return dw;
    }

    private static Job job(String identityId) {
        Job job = new Job();
        job.setId("job-1");
        job.setIdentityId(identityId);
        return job;
    }

    @Test
    @DisplayName("base gérée : graal_migrate et le mot de passe du gestionnaire (identité contrôlée) ; le secret de graal_ro n'est jamais ouvert ; l'entrepôt d'origine n'est pas modifié")
    void aManagedDatabaseGetsTheMigrationAccount() {
        DataWarehouse dw = managed();
        Mockito.when(this.warehouses.internalMigrationPassword(any(), eq(dw), eq("identite-1"))).thenReturn(Mono.just(MIGRATION));

        StepVerifier.create(this.scheduler.targetDatabaseAccount(TemplateModels.tenant(), dw, job("identite-1")))
                .assertNext(account -> {
                    assertThat(account.password()).isEqualTo(MIGRATION);
                    assertThat(account.dataWarehouse().getUsername()).isEqualTo("graal_migrate");
                    assertThat(account.dataWarehouse().getPassword()).isNull();
                    assertThat(JdbcUtils.getUrl(account.dataWarehouse(), TemplateModels.tenant(), null))
                            .isEqualTo("jdbc:postgresql://dw-x.ns.svc:5432/preuve?currentSchema=public");
                    assertThat(account.toString()).doesNotContain(MIGRATION);
                })
                .verifyComplete();
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(any(), anyString());
        assertThat(dw.getUsername()).isEqualTo("graal_ro");
        assertThat(dw.getPassword()).isEqualTo("secret-graal-ro");
    }

    @Test
    @DisplayName("base gérée, identité qui ne peut pas écrire : le refus du gestionnaire remonte, aucun secret ouvert")
    void anIdentityThatMayNotWriteIsRefused() {
        DataWarehouse dw = managed();
        dw.setOptions(new MariaDBOptions());
        Mockito.when(this.warehouses.internalMigrationPassword(any(), eq(dw), eq("lectrice")))
                .thenReturn(Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("needs /datawarehouse/edit")));
        StepVerifier.create(this.scheduler.targetDatabaseAccount(TemplateModels.tenant(), dw, job("lectrice")))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("DATAWAREHOUSE_INVALID"));
        Mockito.verify(this.secrets, Mockito.never()).findSecretById(any(), anyString());
    }

    @Test
    @DisplayName("base externe : son compte et son secret, comme avant ; le compte de migration n'est pas demandé")
    void anExternalDatabaseKeepsItsAccount() {
        DataWarehouse dw = managed();
        dw.setType("external");
        dw.setUsername("app");
        Secret secret = new Secret();
        secret.setData(Base64.getEncoder().encodeToString(EXTERNAL.getBytes(StandardCharsets.UTF_8)));
        Mockito.when(this.secrets.findSecretById(any(), eq("secret-graal-ro"))).thenReturn(Mono.just(secret));
        StepVerifier.create(this.scheduler.targetDatabaseAccount(TemplateModels.tenant(), dw, job("identite-1")))
                .assertNext(account -> {
                    assertThat(account.password()).isEqualTo(EXTERNAL);
                    assertThat(account.dataWarehouse()).isSameAs(dw);
                    assertThat(account.dataWarehouse().getUsername()).isEqualTo("app");
                })
                .verifyComplete();
        Mockito.verify(this.warehouses, Mockito.never()).internalMigrationPassword(any(), any(), any());
    }
}
