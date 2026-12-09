// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

import java.util.List;
import java.util.Map;

/** A call to an HTTP API made by graal-api (ADR 0102). */
@Data
public class HttpTask extends Task {
    private String connectionId;
    private String url;
    private String method;
    private String path;
    private Map<String, String> query;
    private Map<String, String> headers;
    private String body;
    private String contentType;
    private List<Integer> expectedStatus;
    private String successCondition;
}
