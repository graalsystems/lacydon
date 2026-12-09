package graal.systems.billing;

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

import graal.systems.core.Company;
import graal.systems.core.Contact;
import graal.systems.core.Metadata;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import java.io.Serializable;
import java.time.Instant;

@Data
public class Subscription implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;
    /**
     * Represent the instant of the creation of this subscription.
     */
    private Instant created;

    private Instant updated;

    private Company company;

    private Contact contact;

    private String status;

    private Metadata metadata;

    @Transient
    public boolean isNew() {
        return true;
    }

}
