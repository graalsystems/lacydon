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
 * Le type {@code hadoop-assess} (ADR 0105, lot H6) : un run de la PLATEFORME (image {@code hadoop-assess}) qui lit
 * le parc Hadoop du client par les connexions du projet, sans jamais lui écrire, et imprime son évaluation
 * ({@code GRAAL_RUN_REPORT}, {@code GRAAL_RUN_RESULTS}). Chaque source est facultative ; il en faut une.
 *
 * <ul>
 *   <li>ResourceManager, JobHistory, Oozie, Ranger : une connexion {@code http} sans authentification, ou
 *       Kerberos (SPNEGO) par le ticket du run — le principal d'une connexion {@code hdfs} kerbérisée citée ;</li>
 *   <li>WebHDFS : une connexion {@code hdfs} ({@code hdfs_paths} : les répertoires à mesurer).</li>
 * </ul>
 */
@Data
public class HadoopAssessOptions extends Options {
    private String resourceManagerConnectionId;
    private String jobHistoryConnectionId;
    private String oozieConnectionId;
    private String rangerConnectionId;
    private String hdfsConnectionId;
    /** Les répertoires HDFS mesurés (absolus) ; absents : {@code /}. */
    private List<String> hdfsPaths;
    /** La fenêtre des applications YARN lues, en jours (30 par défaut). */
    private Integer windowDays;
    /** Le nombre maximal d'applications (et d'exécutions Oozie) lues par source (1 000 par défaut). */
    private Integer maxApplications;
}
