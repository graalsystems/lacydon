package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.util.List;

/**
 * Le type {@code iceberg-migration} (ADR 0105, lot H4) : des tables Hive du métastore du client (connexion
 * {@code hive-metastore}, H2) converties en tables Iceberg du catalogue {@code graal} du locataire, par un script Spark
 * de la plateforme (image {@code spark}).
 *
 * <ul>
 *   <li>{@code copy} (défaut) : les données sont RÉÉCRITES dans l'entrepôt de graal, partitions gardées — ce qui sort
 *       vraiment d'Hadoop ;</li>
 *   <li>{@code snapshot}, {@code add_files} : table Iceberg qui RÉFÉRENCE les fichiers en place (HDFS du client) ;</li>
 *   <li>{@code migrate} : remplace la table Hive par une table Iceberg DANS le métastore du client — une écriture chez
 *       lui, refusée sans {@code allow_migrate}.</li>
 * </ul>
 */
@Data
public class IcebergMigrationOptions extends Options {
    private String metastoreConnectionId;
    /** La connexion {@code hdfs} où vivent les fichiers des tables (egress, ticket Kerberos) ; facultative. */
    private String hdfsConnectionId;
    /** Les tables, {@code base.table}. */
    private List<String> tables;
    /** {@code copy}, {@code snapshot}, {@code add_files} ou {@code migrate}. */
    private String action;
    /**
     * RETIRÉ le 2026-11-05 : le namespace cible est toujours celui du locataire ({@code t_<locataire>}), le seul que
     * la façade Iceberg lui ouvre. Gardé pour REFUSER une valeur (400) au lieu de l'ignorer en silence ; jamais rendu.
     */
    private String targetNamespace;
    /** Exigé à {@code true} pour {@code migrate}. */
    private Boolean allowMigrate;
}
