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
 * Les sondes des connexions de données hors bases (lot L07) : SFTP, API REST, HDFS et l'aperçu de
 * fichier. Importée par le domaine du contexte {@code system} (même drapeau,
 * {@code graal.system.domain.enabled}) ; les bases passent par {@code system.sql}.
 */
@Configuration(proxyBeanMethods = false)
@Import({SftpConnectionProbe.class, HttpConnectionProbe.class, HdfsConnectionProbe.class, HiveMetastoreConnectionProbe.class,
        FilePreviewProbe.class})
public class ConnectionProbeConfig {
}
