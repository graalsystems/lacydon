package graal.systems.ai.adapter;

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

import java.util.Map;

/**
 * The verification of a DAG by the low-code engine ({@code POST /tasks/actions}, {@code type: verify}),
 * UNDER THE CALLER'S IDENTITY ({@code /lowcode/execute} on the tenant).
 */
public interface LowCodeVerifierAdapter {

    /** The engine's report ({@code valid}, {@code errors}…), as it returns it. */
    Mono<Map<String, Object>> verify(Tenant tenant, String language, Map<String, Object> dag);
}
