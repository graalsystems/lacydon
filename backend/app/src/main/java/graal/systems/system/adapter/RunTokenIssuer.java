package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

/**
 * Issues a RUN TOKEN (ADR 0029, extended by ADR 0042 §2) to the identity of a job whose run is running: the
 * token the run presents to the Iceberg façade AND to the MLflow proxy of its project, valid as long as the
 * run is not finished (the identity's Keycloak token expires within a few minutes). It gives no permission
 * that the identity does not have.
 *
 * <p>The caller is read from the security context: only the job's identity (Keycloak CLIENT token,
 * not a run token) obtains a token, for a running run of a job of THIS project.</p>
 */
public interface RunTokenIssuer {

    /**
     * @return the token; {@code FeatureDisabledException} if no key is configured,
     *         an {@code UNAUTHORIZED} error (403) if the caller is not the identity of a running run of the
     *         project
     */
    Mono<String> issue(Tenant tenant, String projectId, String jobId, String runId);
}
