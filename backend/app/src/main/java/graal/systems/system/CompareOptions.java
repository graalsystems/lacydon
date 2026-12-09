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
 * Le type {@code compare} (ADR 0105, lot H8) : compare deux jeux de données — l'ancien (Hive du client) et le nouveau
 * (Iceberg de graal) pendant le double run — par un script Spark de la plateforme. Chaque côté est
 * {@code graal:<namespace>.<table>} (catalogue Iceberg du locataire), {@code hive:<base>.<table>} (métastore du client,
 * {@code metastore_connection_id}) ou {@code parquet:}/{@code orc:}{@code s3a://<bucket>/<préfixe>} (un bucket du projet).
 * Le verdict ({@code equal}) va aux résultats du run, lisibles par une {@code ConditionTask} du workflow.
 */
@Data
public class CompareOptions extends Options {
    private String left;
    private String right;
    /** Les colonnes clés : avec elles, lignes absentes d'un côté et lignes différentes ; sans, comparaison multiensemble. */
    private List<String> keys;
    /** Les colonnes comparées ; absentes : toutes celles des deux côtés. */
    private List<String> columns;
    /** L'écart relatif toléré sur les sommes numériques (0 par défaut). */
    private Double tolerance;
    /** Les lignes divergentes rapportées (clés seulement), 20 par défaut, 100 au plus. */
    private Integer sampleRows;
    /** Vrai : un écart fait échouer le run ; faux ou absent : le run réussit et le verdict est dans ses résultats. */
    private Boolean failOnDifference;
    /** Le métastore Hive d'un côté {@code hive:} (H2). */
    private String metastoreConnectionId;
    /**
     * Le HDFS où vivent les fichiers des tables d'un côté {@code hive:} (connexion {@code hdfs} du projet) : son namenode et
     * ses datanodes sont ouverts au run, Kerberos compris. Sans lui, une table Hive posée sur le HDFS du client ne se lit pas
     * (egress fermé, mesuré sur k3s le 2026-11-05).
     */
    private String hdfsConnectionId;
}
