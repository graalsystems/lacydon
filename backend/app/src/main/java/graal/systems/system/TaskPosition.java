// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

import java.io.Serializable;

/** Where the console draws a workflow step (ADR 0102). */
@Data
public class TaskPosition implements Serializable {
    private Double x;
    private Double y;
}
