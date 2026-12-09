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
 * Le type {@code hdfs-copy} (ADR 0105, lot H3) : copie de répertoires HDFS du client vers un bucket S3 du projet, par
 * {@code hadoop distcp} en local dans l'image {@code hadoop}, puis vérification (fichiers et octets de chaque côté).
 * La connexion {@code hdfs} donne le namenode (RPC) et, kerbérisée, le ticket du run (H1) ; le bucket de
 * {@code target} donne ses clés aux règles des runs Hadoop ({@code HadoopS3Access}).
 */
@Data
public class HdfsCopyOptions extends Options {
    private String hdfsConnectionId;
    /** Les répertoires HDFS copiés (absolus), chacun vers {@code <target>/<son nom>}. */
    private List<String> sources;
    /** {@code s3a://<bucket>[/<préfixe>]} : un bucket du projet que l'identité du job lit et écrit. */
    private String target;
    /** Vrai : réécrit tout ({@code -overwrite}) ; faux ou absent : ne copie que ce qui manque ou diffère ({@code -update}). */
    private Boolean overwrite;
    /** Faux : pas de vérification après copie ; absent : vérification. */
    private Boolean verify;
    /** Le nombre de copies parallèles ({@code -m}) ; absent : les cœurs du type d'instance. */
    private Integer maxMaps;
}
