package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.JobSchedulerAdapter;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.*;
import graal.systems.core.date.InstantFactory;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;

// Debt 13: the InternalException handler is UNIQUE (app.errors); it used to come
// from a copy in each module's api package, which the slice context picked up.
@org.springframework.context.annotation.Import(graal.systems.app.errors.InternalErrorWebExceptionHandler.class)
public abstract class BaseHanderTests {

    public Jwt jwt() {
        Jwt.Builder jwtBuilder = Jwt.withTokenValue("token").header("alg", "none").claim(JwtClaimNames.SUB, "user")
                .claim("scope", "read");
        return jwtBuilder.build();
    }

    public Jwt.Builder jwtBuilder() {
        Jwt.Builder jwtBuilder = Jwt.withTokenValue("token").header("alg", "none").claim(JwtClaimNames.SUB, "user")
                .claim("scope", "read");
        return jwtBuilder;
    }

    @MockitoBean
    protected HistoryManagerInputPort historyManagerInputPort;

    @MockitoBean
    protected SocialManagerInputPort socialManagerInputPort;

    // Orchestration (2026-10-10): backfills and triggers, swept along with the api package.
    @MockitoBean
    protected graal.systems.system.port.BackfillManagerInputPort backfillManagerInputPort;

    @MockitoBean
    protected graal.systems.system.port.TriggerManagerInputPort triggerManagerInputPort;

    // Apply by name (lot L6, 2026-10-21): `ApplyRestApiConfig` is swept along with the api package.
    @MockitoBean
    protected graal.systems.system.port.ApplyManagerInputPort applyManagerInputPort;

    // The run window counters (lot L5, 2026-10-21), read by JobHandler and WorkflowHandler.
    @MockitoBean
    protected graal.systems.system.port.RunStatsInputPort runStatsEnricher;

    // A run's kept log and report (lots L3+L4, 2026-10-21), read by JobHandler.
    @MockitoBean
    protected graal.systems.system.port.RunRetentionManagerInputPort runRetentionManagerInputPort;
    /** The latest alert deliveries of a job (`GET /jobs/{id}/notification-deliveries`, 2026-10-19). */
    @MockitoBean
    protected graal.systems.system.port.NotificationManagerInputPort notificationManagerInputPort;

    @MockitoBean
    protected InfrastructureManagerInputPort infrastructureManagerInputPort;
    @MockitoBean
    protected ExperimentManagerInputPort experimentManagerInputPort;

    @MockitoBean
    protected WorkspaceManagerInputPort workspaceManagerInputPort;

    /** Interactive sessions (ADR 0042 §5): `RestApiConfig` routes `/sessions` to `SessionHandler`. */
    @MockitoBean
    protected SessionManagerInputPort sessionManagerInputPort;

    @MockitoBean
    protected StreamManagerInputPort streamManagerInputPort;

    @MockitoBean
    protected DeviceManagerInputPort deviceManagerInputPort;

    @MockitoBean
    protected EnrollmentManagerInputPort enrollmentManagerInputPort;

    @MockitoBean
    protected QuotaManagerInputPort quotaManagerInputPort;

    @MockitoBean
    protected BridgeManagerInputPort bridgeManagerInputPort;

    @MockitoBean
    protected JobSchedulerAdapter jobSchedulerAdapter;

    // InfrastructureHandler chooses its view (Internal or Public) by isPlatformAdministrator (2026-10-03):
    // a bare mock would return null, hence a default of "not platform administrator".
    @MockitoBean
    protected graal.systems.security.rbac.RbacService rbacService;

    @org.junit.jupiter.api.BeforeEach
    void notThePlatformByDefault() {
        org.mockito.Mockito.when(this.rbacService.isPlatformAdministrator()).thenReturn(reactor.core.publisher.Mono.just(false));
    }

    @MockitoBean
    protected LibraryManagerInputPort libraryManagerInputPort;

    @MockitoBean
    protected RuntimeManagerInputPort runtimeManagerInputPort;

    @MockitoBean
    protected JobManagerInputPort jobManagerInputPort;

    /** 2026-12-05: idempotent creations (`Idempotency-Key`), read by JobHandler and ProjectHandler. */
    @MockitoBean
    protected IdempotentCreationInputPort idempotentCreationInputPort;

    @MockitoBean
    protected WorkflowManagerInputPort workflowManagerInputPort;

    @MockitoBean
    protected ProjectManagerInputPort projectManagerInputPort;

    /** ADR 0137: the definitions of a project (ProjectBundleHandler), swept along with the api package. */
    @MockitoBean
    protected ProjectBundleInputPort projectBundleInputPort;

    @MockitoBean
    protected MetricManagerInputPort metricManagerInputPort;

    @MockitoBean
    protected TenantWebArgumentResolver tenantWebArgumentResolver;

    @MockitoBean
    protected SecretManagerInputPort secretManagerInputPort;

    /** ADR 0095: the tenant's external vault (SecretStoreHandler). */
    @MockitoBean
    protected graal.systems.system.port.SecretStoreManagerInputPort secretStoreManagerInputPort;

    /** Lot KG1: the tenant's managed Kerberos KDC (ManagedKdcHandler). */
    @MockitoBean
    protected graal.systems.system.port.ManagedKdcManagerInputPort managedKdcManagerInputPort;

    /** ADR 0114, lot K2: Kerberos realms and identities (KerberosIdentityHandler). */
    @MockitoBean
    protected graal.systems.system.port.KerberosIdentityManagerInputPort kerberosIdentityManagerInputPort;

    /** ADR 0120 (2026-11-14): managed data stores and the policy of their engines. */
    @MockitoBean
    protected graal.systems.system.port.DataStoreManagerInputPort dataStoreManagerInputPort;
    @MockitoBean
    protected graal.systems.system.port.DataStorePolicyInputPort dataStorePolicyInputPort;

    @MockitoBean
    protected EventManagerInputPort eventManagerInputPort;

    @MockitoBean
    protected LoggingManagerInputPort loggingManagerInputPort;

    @MockitoBean
    protected SearchManagerInputPort searchManagerInputPort;


    @MockitoBean
    protected InstantFactory instantFactory;

    @MockitoBean
    protected TenantManagerInputPort tenantManagerInputPort;

    @MockitoBean
    protected BucketManagerInputPort bucketManagerInputPort;

    @MockitoBean
    protected InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    @MockitoBean
    protected DataWarehouseManagerInputPort dataWarehouseManagerInputPort;
    @MockitoBean
    protected EndpointManagerInputPort endpointManagerInputPort;
    @MockitoBean
    protected GraphManagerInputPort graphManagerInputPort;
    @MockitoBean
    protected ModelHandler modelHandler;
    /** F7.4 (ADR 0063): the out-of-contract route of an endpoint's model; its dependencies are not in this harness. */
    @MockitoBean
    protected ServingModelHandler servingModelHandler;
    // Lot L07: data connections, lineage and quality, low-code preview.
    @MockitoBean
    protected graal.systems.system.port.DataConnectionManagerInputPort dataConnectionManagerInputPort;
    /** 2026-11-06: the outgoing flows of connections (firewall screen). */
    @MockitoBean
    protected graal.systems.system.port.ConnectionEgressManagerInputPort connectionEgressManagerInputPort;
    @MockitoBean
    protected graal.systems.system.port.LineageManagerInputPort lineageManagerInputPort;
    @MockitoBean
    protected graal.systems.system.port.LowCodePreviewManagerInputPort lowCodePreviewManagerInputPort;
    @MockitoBean
    protected graal.systems.system.port.OozieImportInputPort oozieImportInputPort;
    @MockitoBean
    protected graal.systems.system.port.RangerImportInputPort rangerImportInputPort;
}
