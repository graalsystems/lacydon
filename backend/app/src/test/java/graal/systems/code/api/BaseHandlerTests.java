package graal.systems.code.api;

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

import graal.systems.code.port.CodeManagerInputPort;
import graal.systems.code.port.LowCodeManagerInputPort;
import graal.systems.code.port.TenantManagerInputPort;
import graal.systems.core.date.InstantFactory;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

// Debt 13: the InternalException handler is UNIQUE (app.errors); it used to come
// from a copy in each module's api package, which the slice context picked up.
@org.springframework.context.annotation.Import(graal.systems.app.errors.InternalErrorWebExceptionHandler.class)
public abstract class BaseHandlerTests {

    @MockitoBean
    protected InstantFactory instantFactory;

    @MockitoBean
    protected CodeManagerInputPort codeManagerInputPort;

    @MockitoBean
    protected LowCodeManagerInputPort lowCodeManagerInputPort;

    @MockitoBean
    protected TenantWebArgumentResolver tenantWebArgumentResolver;

    @MockitoBean
    protected TenantManagerInputPort tenantManagerInputPort;
}
