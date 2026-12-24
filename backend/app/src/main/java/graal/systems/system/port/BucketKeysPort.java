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
import reactor.core.publisher.Mono;

import java.util.Optional;

/**
 * The S3 keys of a bucket for an identity, under the rules of runs ({@code LowCodeS3Credentials}): the bucket
 * carries
 * the label {@code graal.systems/project} = the named project, and the identity has {@code /bucket/read} AND
 * {@code /bucket/edit} on it, through its own assignments only. Used by the YARN bridge (ADR 0054): the Hadoop
 * client
 * writes its staging and reads its data in the bridge's bucket. Empty on any refusal, without saying which
 * criterion fails.
 */
public interface BucketKeysPort {

    /**
     * The keys in clear text: never logged ({@link #toString()} masks them). {@code sessionToken}: present for
     * TEMPORARY keys (STS); {@code endpoint} and {@code region}: those of the bucket (not secrets), to reach its
     * STS.
     */
    record Keys(String accessKey, String secretKey, String sessionToken, String endpoint, String region) {

        public Keys(String accessKey, String secretKey) {
            this(accessKey, secretKey, null, null, null);
        }

        @Override
        public String toString() {
            return "Keys[***]";
        }
    }

    Mono<Optional<Keys>> keysFor(Tenant tenant, String identityId, String projectId, String bucketName);
}
