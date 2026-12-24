package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Bridge;

import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * What the bridges domain asks the YARN bridge (ADR 0054): the configuration of a stock Hadoop client for
 * a {@code yarn} bridge — {@code *-site.xml} files and, when {@code withToken} (the domain has verified that
 * the caller can modify the bridge and use its identity), the token file and the S3 keys of the bridge's bucket
 * if its identity is entitled to them ({@link BucketKeysPort}). Implemented by the bridge adapter
 * ({@code graal.systems.system.yarn}).
 */
public interface YarnBridgeClientPort {

    /** The file of the S3 keys of the bridge's bucket ({@code AWS_*}), in the returned configuration. */
    String S3_FILE = "graal-s3.env";

    /**
     * @param withToken  return the token file (the caller can modify the bridge and use its identity)
     * @param withS3Keys also return {@link #S3_FILE} if the bridge's identity is entitled to it (requires {@code
     * withToken})
     */
    Mono<Map<String, String>> clientConfiguration(Tenant tenant, Bridge bridge, boolean withToken, boolean withS3Keys);
}
