package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * The model of the {@code notebook.run.sh.ftl} template (ADR 0042 §4): the user's values
 * reach the template already ENCODED (inline notebook and parameters in base64, the rest in
 * single quotes via {@code shq}). Shared by the Kubernetes scheduler and by the edge path
 * (ADR 0085), which render the same {@code run.sh}.
 */
public final class NotebookRunModel {

    private NotebookRunModel() {
    }

    public static Map<String, Object> of(NotebookOptions notebook) {
        Map<String, Object> model = new HashMap<>();
        java.util.Base64.Encoder b64 = java.util.Base64.getEncoder();
        boolean inline = notebook.getSource() != null && !notebook.getSource().isBlank();
        model.put("notebookSourceB64", inline ? b64.encodeToString(notebook.getSource().getBytes(StandardCharsets.UTF_8)) : "");
        model.put("notebookPath", inline ? "" : notebook.getNotebook().trim());
        Map<String, Object> parameters = notebook.getParameters() == null ? Map.of() : notebook.getParameters();
        model.put("notebookParamsB64", b64.encodeToString(tools.jackson.databind.json.JsonMapper.builder().build()
                .writeValueAsBytes(parameters)));
        model.put("notebookKernel", notebook.getKernel() == null || notebook.getKernel().isBlank() ? "python3" : notebook.getKernel());
        model.put("notebookCellTimeout", notebook.getCellTimeoutSeconds() == null ? 600 : notebook.getCellTimeoutSeconds());
        model.put("notebookExperiment", notebook.getExperiment() == null || notebook.getExperiment().isBlank() ? "notebooks" : notebook.getExperiment());
        return model;
    }
}
