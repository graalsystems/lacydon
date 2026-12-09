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
 * Le modèle du gabarit {@code notebook.run.sh.ftl} (ADR 0042 §4) : les valeurs de l'utilisateur
 * passent au gabarit déjà ENCODÉES (notebook inline et paramètres en base64, le reste entre
 * apostrophes par {@code shq}). Partagé par l'ordonnanceur Kubernetes et par le chemin edge
 * (ADR 0085), qui rendent le même {@code run.sh}.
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
