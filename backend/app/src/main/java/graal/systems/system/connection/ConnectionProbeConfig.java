package graal.systems.system.connection;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * The probes of the data connections other than databases (lot L07): SFTP, REST API, HDFS and file
 * preview. Imported by the domain of the {@code system} context (same flag,
 * {@code graal.system.domain.enabled}); databases go through {@code system.sql}.
 */
@Configuration(proxyBeanMethods = false)
@Import({SftpConnectionProbe.class, HttpConnectionProbe.class, HdfsConnectionProbe.class, HiveMetastoreConnectionProbe.class,
        FilePreviewProbe.class})
public class ConnectionProbeConfig {
}
