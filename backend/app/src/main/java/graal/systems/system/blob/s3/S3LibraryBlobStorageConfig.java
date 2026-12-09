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
 * Les beans de ce module, <strong>nommes</strong> : {@link S3LibraryBlobStorageAdapter}, et le
 * {@link S3BlobStorageClient} partage de {@code s3-blob-storage}.
 *
 * <h2>Pourquoi un {@code @Import} et plus un {@code @ComponentScan} (C7, 2026-09-28)</h2>
 * <p>{@code s3-data-blob-storage}, {@code s3-library-blob-storage}, {@code s3-model-blob-storage}
 * et {@code s3-blob-storage} rangent leurs classes dans le MEME paquet,
 * {@code graal.systems.system.blob.s3}. Chacune des trois configurations balayait ce paquet, donc
 * ramassait aussi les adaptateurs des deux autres : dans {@code graal-api}, {@code graal.system.s3-library-blob-storage.enabled=false}
 * ne coupait rien (« debordement », mesure par {@code FeatureFlagsContractTest}). Importer deux fois
 * {@link S3BlobStorageClient} depuis deux configurations est sans effet : Spring ne l'enregistre
 * qu'une fois. Quand ce module est coupe, {@code DisabledAdapters} (module app) fournit les ports
 * qui repondent 501 {@code feature_disabled}.</p>
 */
@Configuration
@Import({S3LibraryBlobStorageAdapter.class, S3BlobStorageClient.class})
public class S3LibraryBlobStorageConfig {

}
