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
 * An Apache Beam pipeline (registry §0, {@code docs/design/run-orchestrator.md} §3.22), in Java or in
 * Python ({@code language}):
 * <ul>
 *   <li><strong>Java</strong> (default): {@code beam-java} image, the {@code main_library} jar;</li>
 *   <li><strong>Python</strong> (2026-11-09): {@code beam-python} image, the entry point {@code file}
 *       (a file of {@code /workspace}, a job library) or {@code module} ({@code python3 -m}),
 *       one or the other; {@code main_library}, {@code main_class_name} and {@code properties} make
 *       no sense there (refused, 400).</li>
 * </ul>
 * Runner: DirectRunner in the run's pod, or FlinkRunner on a standalone Flink cluster created FOR the
 * run ({@link FlinkClusterSpec}: one JobManager and {@code numberTaskManagers} TaskManagers, deleted at
 * the end; in Python, the TaskManagers run the {@code flink-beam} image, which carries the Python SDK
 * harness). The Spark runner is not in the images: refused at creation (400).
 *
 * <p>The two helper methods are NOT bean accessors ({@code usesPython()},
 * {@code normalizedLanguage()}): Jackson does not write them into the job's JSON.</p>
 */
@Getter
@Setter
public class BeamOptions extends JvmOptions {
    public static final String DIRECT = "direct";
    public static final String FLINK = "flink";
    public static final String JAVA = "java";
    public static final String PYTHON = "python";

    /** {@code direct} (default) or {@code flink}. */
    private String runner;
    private String jobManagerInstanceType;
    private String taskManagerInstanceType;
    private Integer numberTaskManagers;
    /** {@code java} (default, also when absent) or {@code python}. */
    private String language;
    /** Python: the pipeline file, relative to {@code /workspace} ({@code python3 /workspace/<file>}). */
    private String file;
    /** Python: the pipeline module ({@code python3 -m <module>}), instead of {@code file}. */
    private String module;

    /** The normalized language (lowercase): {@code java} if absent. */
    public String normalizedLanguage() {
        String value = StringUtils.trimToEmpty(this.language).toLowerCase(Locale.ROOT);
        return value.isEmpty() ? JAVA : value;
    }

    /** Un pipeline Beam Python ({@code language = python}). */
    public boolean usesPython() {
        return PYTHON.equals(normalizedLanguage());
    }
}
