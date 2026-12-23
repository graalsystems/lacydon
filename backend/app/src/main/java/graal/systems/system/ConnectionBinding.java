package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/**
 * The binding of a job to a data connection of ITS project (ADR 0109, 2026-11-05): the run receives the
 * elements of
 * the connection as environment variables {@code <prefix>_HOST}, {@code <prefix>_PASSWORD}… — secret values
 * through the run's Secret ({@code secretKeyRef}), never in clear in the Job. Rules: {@link
 * ConnectionBindingRules}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ConnectionBinding implements Serializable {

    public static final String SOURCE = "source";
    public static final String DESTINATION = "destination";

    /** A data connection of the job's project ({@code /projects/{projectId}/connections}). */
    private String connectionId;
    /** {@value #SOURCE} or {@value #DESTINATION}: an {@code s3} destination requires {@code /bucket/edit}. */
    private String role;
    /** {@code ^[A-Z][A-Z0-9_]{0,47}$}, unique within the job. */
    private String prefix;
}
