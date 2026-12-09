package graal.systems.support.adapter;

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

import graal.systems.core.Tenant;
import graal.systems.support.Ticket;
import reactor.core.publisher.Mono;

public interface MessageSenderAdapter {

    Mono<Void> sendWelcomeMail(Tenant tenant, String firstname, String email);

    Mono<Void> sendBusinessNotificationMessage(Ticket ticket);
}
