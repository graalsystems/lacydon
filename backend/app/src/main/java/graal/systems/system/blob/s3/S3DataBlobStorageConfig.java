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
 * Les beans de ce module, <strong>nommes</strong> : {@link S3DataBlobStorageAdapter}, {@link S3BucketStorageAdapter},
 * {@link graal.systems.system.blob.azure.AzureBucketStorageAdapter} (depuis le 2026-10-27), et le
 * {@link S3BlobStorageClient} partage de {@code s3-blob-storage}.
 *
 * <h2>Pourquoi un {@code @Import} et plus un {@code @ComponentScan} (C7, 2026-09-28)</h2>
 * <p>{@code s3-data-blob-storage}, {@code s3-library-blob-storage}, {@code s3-model-blob-storage}
 * et {@code s3-blob-storage} rangent leurs classes dans le MEME paquet,
 * {@code graal.systems.system.blob.s3}. Chacune des trois configurations balayait ce paquet, donc
 * ramassait aussi les adaptateurs des deux autres : dans {@code graal-api}, {@code graal.system.s3-data-blob-storage.enabled=false}
 * ne coupait rien (« debordement », mesure par {@code FeatureFlagsContractTest}). Importer deux fois
 * {@link S3BlobStorageClient} depuis deux configurations est sans effet : Spring ne l'enregistre
 * qu'une fois. Quand ce module est coupe, {@code DisabledAdapters} (module app) fournit les ports
 * qui repondent 501 {@code feature_disabled}.</p>
 */
@Configuration
@Import({S3DataBlobStorageAdapter.class, S3BucketStorageAdapter.class, S3BlobStorageClient.class,
        // 2026-10-27 : les buckets Azure Blob, sous le même drapeau que les buckets S3 — coupé, le
        // bouchon de DisabledModuleAdapters répond 501 pour TOUT bucket, Azure compris.
        graal.systems.system.blob.azure.AzureBucketStorageAdapter.class})
public class S3DataBlobStorageConfig {

}
