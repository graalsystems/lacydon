package graal.systems.support;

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

import lombok.Data;
import org.springframework.data.annotation.Id;

import java.time.Instant;

@Data
public class Ticket {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    private String tenantId;
    /**
     * The title.
     */
    private String title;

    private TicketStatus status;
    /**
     * A description.
     */
    private String description;

    private Details details;
    /**
     * Represent the instant of the creation of this ticket.
     */
    private Instant created;
    /**
     * Represent the instant when the ticket has been updated.
     */
    private Instant updated;

}
