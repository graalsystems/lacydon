package graal.systems.system.blob.project.s3;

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

import graal.systems.system.blob.s3.S3BlobStorageClient;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/*
 * S3ProjectBlobStorageAdapter injecte le S3BlobStorageClient de s3-blob-storage. Il arrivait par le
 * balayage de graal.systems.system.blob.s3 que faisaient les trois autres modules S3 ; depuis que
 * ceux-ci importent leurs beans nommement (C7, 2026-09-28), chacun importe le client dont il a
 * besoin — celui-ci compris, pour demarrer meme si les trois autres sont coupes.
 */
@Configuration
@ComponentScan(basePackageClasses = S3ProjectBlobStorageConfig.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
@Import(S3BlobStorageClient.class)
public class S3ProjectBlobStorageConfig {

}
