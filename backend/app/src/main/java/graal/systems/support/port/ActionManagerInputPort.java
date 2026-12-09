package graal.systems.support.port;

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

import graal.systems.support.Action;
import graal.systems.support.Ticket;
import reactor.core.publisher.Mono;

public interface ActionManagerInputPort {

    Mono<Action> execute(Ticket ticket, Action action);
}
