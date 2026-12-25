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

// Debt 13: the InternalException handler is UNIQUE (app.errors); it used to come
// from a copy in each module's api package, which the slice context picked up.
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

    /** R2.4: the iam router also serves GET /audit/actions (AuditActionHandler). */
    @MockitoBean
    protected graal.systems.iam.port.AuditActionManagerInputPort auditActionManagerInputPort;

    /** F8.8 (2026-10-11): the /mfa-policy route of the iam router. */
    @MockitoBean
    protected graal.systems.iam.port.MfaPolicyManagerInputPort mfaPolicyManagerInputPort;

    /** ADR 0138: the {@code /me/tokens} and {@code /users/{user_id}/tokens} routes of the iam router. */
    @MockitoBean
    protected PersonalTokenInputPort personalTokenInputPort;

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    protected graal.systems.security.rbac.RbacService rbacService;

    // "administrator" = isPlatformAdministrator (2026-10-03): a bare mock would return null; by default,
    // not the platform administrator.
    @org.junit.jupiter.api.BeforeEach
    void notThePlatformByDefault() {
        org.mockito.Mockito.when(this.rbacService.isPlatformAdministrator()).thenReturn(reactor.core.publisher.Mono.just(false));
    }
}
