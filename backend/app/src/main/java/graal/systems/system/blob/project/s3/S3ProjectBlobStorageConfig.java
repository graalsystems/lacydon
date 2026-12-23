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
 * S3ProjectBlobStorageAdapter injects the S3BlobStorageClient of s3-blob-storage. It used to arrive through
 * the scan of graal.systems.system.blob.s3 that the three other S3 modules did; since those import their
 * beans by name (C7, 2026-09-28), each imports the client it needs — this one included, so as to start even
 * if the three others are switched off.
 */
@Configuration
@ComponentScan(basePackageClasses = S3ProjectBlobStorageConfig.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
@Import(S3BlobStorageClient.class)
public class S3ProjectBlobStorageConfig {

}
