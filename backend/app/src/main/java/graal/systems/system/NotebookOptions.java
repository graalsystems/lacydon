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
import lombok.EqualsAndHashCode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A NOTEBOOK job (F3.4, ADR 0042 §4): an {@code .ipynb} executed end to end by {@code nbclient},
 * like papermill (cell tagged {@code parameters}, values injected right after), in the platform's
 * {@code jupyter} image. The executed notebook (and its HTML version) is the OUTPUT of the run:
 * stored as artifacts of an MLflow run of the project when tracking is available, summarized in
 * {@code run.metadata.results} in all cases.
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class NotebookOptions extends Options {

    /** Cap of the INLINE notebook ({@link #source}): it travels in the run's ConfigMap (≤ 1 MiB). */
    public static final int MAX_SOURCE_BYTES = 512 * 1024;

    /** The notebook uploaded into {@code /workspace} (job library), relative path. */
    private String notebook;
    /** OR the notebook itself (nbformat 4 JSON), for a short notebook. */
    private String source;
    /** The values injected after the cell tagged {@code parameters} (otherwise at the top). */
    private Map<String, Object> parameters = new LinkedHashMap<>();
    /** The kernel (default {@code python3}). */
    private String kernel;
    /** Timeout of a cell, in seconds (default 600). */
    private Integer cellTimeoutSeconds;
    /** The MLflow experiment of the project where the outputs are stored (default {@code notebooks}). */
    private String experiment;
}
