package graal.systems.notification.port;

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

import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import graal.systems.notification.Message;
import reactor.core.publisher.Mono;

import java.util.Optional;

public interface MessageManagerInputPort {

    Mono<Message> sendMessage(Tenant tenant, Message message, Optional<Blob> attachment);

}
