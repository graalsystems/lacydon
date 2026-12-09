package graal.systems.iam.api;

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

import graal.systems.core.date.InstantFactory;
import graal.systems.iam.port.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

// Dette 13 : le gestionnaire des InternalException est UNIQUE (app.errors) ; il venait avant
// d'une copie dans le paquet api de chaque module, que le contexte de tranche ramassait.
@org.springframework.context.annotation.Import(graal.systems.app.errors.InternalErrorWebExceptionHandler.class)
public abstract class BaseHandlerTests {

    @MockitoBean
    protected UserManagerInputPort userManagerInputPort;

    @MockitoBean
    protected TenantWebArgumentResolver tenantWebArgumentResolver;

    @MockitoBean
    protected IdentityManagerInputPort identityManagerInputPort;

    @MockitoBean
    protected IdentityProviderManagerInputPort identityProviderManagerInputPort;

    @MockitoBean
    protected ApplicationManagerInputPort applicationManagerInputPort;

    @MockitoBean
    protected GroupManagerInputPort groupManagerInputPort;

    @MockitoBean
    protected RoleManagerInputPort roleManagerInputPort;

    @MockitoBean
    protected InstantFactory instantFactory;

    @MockitoBean
    protected TenantManagerInputPort tenantManagerInputPort;

    /** R2.4 : le routeur de l'iam sert aussi GET /audit/actions (AuditActionHandler). */
    @MockitoBean
    protected graal.systems.iam.port.AuditActionManagerInputPort auditActionManagerInputPort;

    /** F8.8 (2026-10-11) : la route /mfa-policy du routeur iam. */
    @MockitoBean
    protected graal.systems.iam.port.MfaPolicyManagerInputPort mfaPolicyManagerInputPort;

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    protected graal.systems.security.rbac.RbacService rbacService;

    // « administrateur » = isPlatformAdministrator (2026-10-03) : un mock nu rendrait null ; par défaut,
    // pas l'administrateur de la plateforme.
    @org.junit.jupiter.api.BeforeEach
    void notThePlatformByDefault() {
        org.mockito.Mockito.when(this.rbacService.isPlatformAdministrator()).thenReturn(reactor.core.publisher.Mono.just(false));
    }
}
