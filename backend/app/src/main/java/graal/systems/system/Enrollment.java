package graal.systems.system;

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

import graal.systems.core.Metadata;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import java.io.Serializable;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.time.Instant;

@Data
public class Enrollment implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    private String description;
    /**
     * Represent the instant of the creation of this enrollment.
     */
    private Instant created;
    /**
     * Represent the instant when the enrollment has been updated.
     */
    private Instant updated;

    private PublicKey platformPublicKey;

    private X509Certificate deviceCertificate;

    /**
     * The edge enrollment code ({@code XXXX-XXXX}, ADR 0085 §7): returned ONCE, in the response of
     * {@code POST /enrollments}, never stored (the database only keeps a fingerprint of it). Absent when
     * agent mode is off.
     */
    @Transient
    private String code;
    /** The installation command to paste on the box, which carries {@link #code}. Same rule. */
    @Transient
    private String installCommand;

    /**
     * A raw bucket containing all the specific properties of the enrollment.
     */
    private Metadata metadata;

    @Transient
    public boolean isNew() {
        return true;
    }

}
