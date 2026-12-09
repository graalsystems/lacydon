package graal.systems.support.api;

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
import graal.systems.support.port.ActionManagerInputPort;
import graal.systems.support.port.ChallengeManagerInputPort;
import graal.systems.support.port.ClientErrorInputPort;
import graal.systems.support.port.TenantManagerInputPort;
import graal.systems.support.port.TicketManagerInputPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

// Dette 13 : le gestionnaire des InternalException est UNIQUE (app.errors) ; il venait avant
// d'une copie dans le paquet api de chaque module, que le contexte de tranche ramassait.
@org.springframework.context.annotation.Import(graal.systems.app.errors.InternalErrorWebExceptionHandler.class)
public abstract class BaseHandlerTests {

    @MockitoBean
    protected InstantFactory instantFactory;

    @MockitoBean
    protected TicketManagerInputPort ticketManagerInputPort;

    @MockitoBean
    protected ChallengeManagerInputPort challengeManagerInputPort;

    @MockitoBean
    protected graal.systems.support.port.SignupGateInputPort signupGate;

    @MockitoBean
    protected ActionManagerInputPort actionManagerInputPort;

    @MockitoBean
    protected TenantWebArgumentResolver tenantWebArgumentResolver;

    @MockitoBean
    protected TenantManagerInputPort tenantManagerInputPort;

    /** {@code ClientErrorHandler} (POST /client-errors, 2026-10-19) est balayé avec le paquet api. */
    @MockitoBean
    protected ClientErrorInputPort clientErrorInputPort;
}
