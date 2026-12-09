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
import org.apache.commons.lang3.StringUtils;

import java.util.Locale;

/**
 * Un pipeline Apache Beam (registre §0, {@code docs/design/orchestrateur-runs.md} §3.22), en Java ou en
 * Python ({@code language}) :
 * <ul>
 *   <li><strong>Java</strong> (défaut) : image {@code beam-java}, le jar {@code main_library} ;</li>
 *   <li><strong>Python</strong> (2026-11-09) : image {@code beam-python}, le point d'entrée {@code file}
 *       (un fichier de {@code /workspace}, bibliothèque du job) ou {@code module} ({@code python3 -m}),
 *       l'un ou l'autre ; {@code main_library}, {@code main_class_name} et {@code properties} n'y ont pas
 *       de sens (refusés, 400).</li>
 * </ul>
 * Runner : DirectRunner dans le pod du run, ou FlinkRunner sur un cluster Flink standalone créé POUR le
 * run ({@link FlinkClusterSpec} : un JobManager et {@code numberTaskManagers} TaskManagers, supprimés à
 * la fin ; en Python, les TaskManagers tournent l'image {@code flink-beam}, qui porte le harnais SDK
 * Python). Le runner Spark n'est pas dans les images : refusé à la création (400).
 *
 * <p>Les deux méthodes d'aide ne sont PAS des accesseurs de bean ({@code usesPython()},
 * {@code normalizedLanguage()}) : Jackson ne les écrit pas dans le JSON du job.</p>
 */
@Getter
@Setter
public class BeamOptions extends JvmOptions {
    public static final String DIRECT = "direct";
    public static final String FLINK = "flink";
    public static final String JAVA = "java";
    public static final String PYTHON = "python";

    /** {@code direct} (défaut) ou {@code flink}. */
    private String runner;
    private String jobManagerInstanceType;
    private String taskManagerInstanceType;
    private Integer numberTaskManagers;
    /** {@code java} (défaut, absent compris) ou {@code python}. */
    private String language;
    /** Python : le fichier du pipeline, relatif à {@code /workspace} ({@code python3 /workspace/<file>}). */
    private String file;
    /** Python : le module du pipeline ({@code python3 -m <module>}), à la place de {@code file}. */
    private String module;

    /** Le langage normalisé (minuscules) : {@code java} s'il est absent. */
    public String normalizedLanguage() {
        String value = StringUtils.trimToEmpty(this.language).toLowerCase(Locale.ROOT);
        return value.isEmpty() ? JAVA : value;
    }

    /** Un pipeline Beam Python ({@code language = python}). */
    public boolean usesPython() {
        return PYTHON.equals(normalizedLanguage());
    }
}
