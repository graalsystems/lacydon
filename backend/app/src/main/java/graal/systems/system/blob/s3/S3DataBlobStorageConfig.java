package graal.systems.system.blob.s3;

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

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * The beans of this module, <strong>named</strong>: {@link S3DataBlobStorageAdapter},
 * {@link S3BucketStorageAdapter}, {@link graal.systems.system.blob.azure.AzureBucketStorageAdapter} (since
 * 2026-10-27), and the shared {@link S3BlobStorageClient} of {@code s3-blob-storage}.
 *
 * <h2>Why an {@code @Import} and no longer a {@code @ComponentScan} (C7, 2026-09-28)</h2>
 * <p>{@code s3-data-blob-storage}, {@code s3-library-blob-storage}, {@code s3-model-blob-storage} and
 * {@code s3-blob-storage} put their classes in the SAME package, {@code graal.systems.system.blob.s3}. Each
 * of the three configurations scanned this package, and therefore also picked up the adapters of the two
 * others: in {@code graal-api}, {@code graal.system.s3-data-blob-storage.enabled=false} cut nothing off
 * ("overflow", measured by {@code FeatureFlagsContractTest}). Importing {@link S3BlobStorageClient} twice
 * from two configurations has no effect: Spring only registers it once. When this module is switched off,
 * {@code DisabledAdapters} (app module) provides the ports that answer 501 {@code feature_disabled}.</p>
 */
@Configuration
@Import({S3DataBlobStorageAdapter.class, S3BucketStorageAdapter.class, S3BlobStorageClient.class,
        // 2026-10-27: Azure Blob buckets, under the same flag as S3 buckets — switched off, the
        // DisabledModuleAdapters stub answers 501 for EVERY bucket, Azure included.
        graal.systems.system.blob.azure.AzureBucketStorageAdapter.class})
public class S3DataBlobStorageConfig {

}
