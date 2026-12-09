// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** The result of {@code POST /projects/{projectId}/workflows/validate} (ADR 0102). */
@Data
public class WorkflowValidation {
    private boolean valid;
    private List<String> errors = new ArrayList<>();
    private List<List<String>> levels = new ArrayList<>();
}
