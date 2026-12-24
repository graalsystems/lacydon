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

// Debt 13: the InternalException handler is UNIQUE (app.errors); it used to come
// from a copy in each module's api package, which the slice context picked up.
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

    /** {@code ClientErrorHandler} (POST /client-errors, 2026-10-19) is swept along with the api package. */
    @MockitoBean
    protected ClientErrorInputPort clientErrorInputPort;
}
