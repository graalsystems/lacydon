// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

import java.io.Serializable;
import java.util.List;

/** A declared parameter of a workflow (ADR 0102). */
@Data
public class WorkflowInput implements Serializable {
    private String name;
    private String type;
    private String defaultValue;
    private Boolean required;
    private String description;
    private List<String> allowed;
}
