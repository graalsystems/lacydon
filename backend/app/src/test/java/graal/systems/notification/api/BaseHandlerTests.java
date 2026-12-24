package graal.systems.notification.api;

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
import graal.systems.notification.port.MessageManagerInputPort;
import graal.systems.notification.port.TenantManagerInputPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

// Debt 13: the InternalException handler is UNIQUE (app.errors); it used to come
// from a copy in each module's api package, which the slice context picked up.
@org.springframework.context.annotation.Import(graal.systems.app.errors.InternalErrorWebExceptionHandler.class)
public abstract class BaseHandlerTests {

    @MockitoBean
    protected InstantFactory instantFactory;

    @MockitoBean
    protected MessageManagerInputPort subscriptionManagerInputPort;

    @MockitoBean
    protected TenantWebArgumentResolver tenantWebArgumentResolver;

    @MockitoBean
    protected TenantManagerInputPort tenantManagerInputPort;
}
