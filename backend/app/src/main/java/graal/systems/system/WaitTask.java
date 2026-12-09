// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

/** A sensor (ADR 0102) : the step waits, without a pod, until a condition is met. */
@Data
public class WaitTask extends Task {
    public static final String HTTP = "http";
    public static final String OBJECT = "object";
    public static final String RUN = "run";

    private String sensor;
    private String connectionId;
    private String url;
    private String path;
    private String condition;
    private String bucketId;
    private String prefix;
    private Integer minCount;
    private String jobId;
    private String workflowId;
    private String since;
    private Integer pokeIntervalSeconds;
    private Boolean softFail;
}
