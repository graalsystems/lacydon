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

// Dette 13 : le gestionnaire des InternalException est UNIQUE (app.errors) ; il venait avant
// d'une copie dans le paquet api de chaque module, que le contexte de tranche ramassait.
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

    // L'orchestration (2026-10-10) : backfills et déclencheurs, balayés avec le paquet api.
    @MockitoBean
    protected graal.systems.system.port.BackfillManagerInputPort backfillManagerInputPort;

    @MockitoBean
    protected graal.systems.system.port.TriggerManagerInputPort triggerManagerInputPort;

    // L'apply par nom (lot L6, 2026-10-21) : `ApplyRestApiConfig` est balayé avec le paquet api.
    @MockitoBean
    protected graal.systems.system.port.ApplyManagerInputPort applyManagerInputPort;

    // Les compteurs de fenêtre des runs (lot L5, 2026-10-21), lus par JobHandler et WorkflowHandler.
    @MockitoBean
    protected graal.systems.system.port.RunStatsInputPort runStatsEnricher;

    // Journal et rapport conservés d'un run (lots L3+L4, 2026-10-21), lus par JobHandler.
    @MockitoBean
    protected graal.systems.system.port.RunRetentionManagerInputPort runRetentionManagerInputPort;
    /** Les derniers envois d'alertes d'un job (`GET /jobs/{id}/notification-deliveries`, 2026-10-19). */
    @MockitoBean
    protected graal.systems.system.port.NotificationManagerInputPort notificationManagerInputPort;

    @MockitoBean
    protected InfrastructureManagerInputPort infrastructureManagerInputPort;
    @MockitoBean
    protected ExperimentManagerInputPort experimentManagerInputPort;

    @MockitoBean
    protected WorkspaceManagerInputPort workspaceManagerInputPort;

    /** Sessions interactives (ADR 0042 §5) : `RestApiConfig` route `/sessions` vers `SessionHandler`. */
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

    // InfrastructureHandler choisit sa vue (Internal ou Public) par isPlatformAdministrator (2026-10-03) :
    // un mock nu rendrait null, d'où un défaut à « pas administrateur de la plateforme ».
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

    /** 2026-12-05 : les créations idempotentes (`Idempotency-Key`), lues par JobHandler et ProjectHandler. */
    @MockitoBean
    protected IdempotentCreationInputPort idempotentCreationInputPort;

    @MockitoBean
    protected WorkflowManagerInputPort workflowManagerInputPort;

    @MockitoBean
    protected ProjectManagerInputPort projectManagerInputPort;

    @MockitoBean
    protected MetricManagerInputPort metricManagerInputPort;

    @MockitoBean
    protected TenantWebArgumentResolver tenantWebArgumentResolver;

    @MockitoBean
    protected SecretManagerInputPort secretManagerInputPort;

    /** ADR 0095 : le coffre externe du locataire (SecretStoreHandler). */
    @MockitoBean
    protected graal.systems.system.port.SecretStoreManagerInputPort secretStoreManagerInputPort;

    /** Lot KG1 : le KDC Kerberos géré du locataire (ManagedKdcHandler). */
    @MockitoBean
    protected graal.systems.system.port.ManagedKdcManagerInputPort managedKdcManagerInputPort;

    /** ADR 0114, lot K2 : les realms et identités Kerberos (KerberosIdentityHandler). */
    @MockitoBean
    protected graal.systems.system.port.KerberosIdentityManagerInputPort kerberosIdentityManagerInputPort;

    /** ADR 0120 (2026-11-14) : les magasins gérés et la politique de leurs moteurs. */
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
    /** F7.4 (ADR 0063) : la route hors contrat du modèle d'un endpoint ; ses dépendances ne sont pas dans ce harnais. */
    @MockitoBean
    protected ServingModelHandler servingModelHandler;
    // Lot L07 : connexions de données, lignage et qualité, aperçu low-code.
    @MockitoBean
    protected graal.systems.system.port.DataConnectionManagerInputPort dataConnectionManagerInputPort;
    /** 2026-11-06 : les flux sortants des connexions (écran du pare-feu). */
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
