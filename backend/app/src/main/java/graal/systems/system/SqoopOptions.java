package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Getter;
import lombok.Setter;

/**
 * Un import ou un export « Sqoop » (registre §0, type {@code apachesqoop}) : la FAÇADE Sqoop de graal
 * (ADR 0045) — les outils et options courants de Sqoop 1.4.7, exécutés par Spark JDBC en mode local dans
 * l'image {@code spark} ; JDBC vers un répertoire S3 ({@code s3a://}), local, ou une table Iceberg du
 * catalogue du locataire ({@code --hive-import --hive-table}). Sqoop 1.4.7 d'origine ne tourne pas sur
 * Hadoop 3.4.
 *
 * <p>{@code command} est la ligne Sqoop SANS le mot {@code sqoop} ({@code import --connect … --table …}),
 * découpée par {@link SqoopCommand} en mots inertes. Un mot de passe en clair ({@code --password})
 * est refusé : {@code passwordEnv} nomme le secret du job qui le porte, écrit dans un fichier du run
 * et passé par {@code --password-file}.</p>
 */
@Getter
@Setter
public class SqoopOptions extends Options {
    private String command;
    private String passwordEnv;
    /**
     * Une connexion de données du projet (ADR 0071) qui fournit {@code --connect}, {@code --username} et le mot de
     * passe (son secret, aux règles des secrets low-code) — Sqoop « clé en main ». Exclut {@code --connect},
     * {@code --username} et {@code passwordEnv}.
     */
    private String connectionId;
    /** Spark DISTRIBUÉ (ADR 0047, ADR 0105 lot H7) : ≥ 2 = un cluster standalone du run ({@link SparkClusterSpec}) ; absent = local. */
    private Integer numberExecutors;
    /** Le type d'instance des workers (à défaut {@code instance_type}). */
    private String executorInstanceType;
}
