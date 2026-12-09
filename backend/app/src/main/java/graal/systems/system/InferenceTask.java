// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

/** A call to an inference service (ADR 0102). */
@Data
public class InferenceTask extends Task {
    public static final String ENDPOINT = "endpoint";
    public static final String LLM = "llm";
    public static final String OPENAI = "openai";
    public static final String KSERVE_V2 = "kserve_v2";

    private String provider;
    private String endpointId;
    private String connectionId;
    private String model;
    private String operation;
    private String prompt;
    private String input;
}
