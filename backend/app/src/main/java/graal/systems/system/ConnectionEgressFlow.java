package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * The OUTBOUND flows that a data connection opens to the runs of the jobs that cite it ({@code
 * options.connections})
 * or bind it ({@code options.connection_bindings}) — {@code GET /connections/egress-flows} (2026-11-06). This
 * is what
 * the NetworkPolicy (and the CiliumNetworkPolicy) of a run of these jobs opens, computed by {@link
 * RunConnections} as
 * at launch: nothing else, and nothing of what the tenant's firewall rules carry ({@code /firewall/rules}).
 *
 * @param refused the reason why no rule can be opened (a run that cites it fails with 400
 *                {@code RUN_CONNECTION_INVALID}); absent otherwise
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record ConnectionEgressFlow(
        @JsonProperty("connection_id") String connectionId,
        @JsonProperty("connection_name") String connectionName,
        @JsonProperty("connection_type") String connectionType,
        @JsonProperty("project_id") String projectId,
        @JsonProperty("managed") Boolean managed,
        @JsonProperty("destinations") List<Destination> destinations,
        @JsonProperty("jobs") List<JobUse> jobs,
        @JsonProperty("refused") String refused) {

    /** Kind of destination: host outside the cluster, cluster service, exact name on 443 (Cilium), pinned host. */
    public static final String HOST = "host";
    public static final String CLUSTER = "cluster";
    public static final String FQDN = "fqdn";
    public static final String PINNED = "pinned";

    /**
     * An opened destination. {@code host}: the host (kinds {@code host}, {@code fqdn}, {@code pinned});
     * {@code namespace}: the reached namespace (kind {@code cluster}, the rule applies to it and the port);
     * {@code address}: the pinned address (kind {@code pinned}, /32 egress).
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record Destination(
            @JsonProperty("kind") String kind,
            @JsonProperty("host") String host,
            @JsonProperty("namespace") String namespace,
            @JsonProperty("port") Integer port,
            @JsonProperty("address") String address) {
    }

    /**
     * A job that opens this flow: {@code cited} if it cites it in {@code options.connections}, {@code bindings} the
     * roles of its bindings ({@code source}, {@code destination}).
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record JobUse(
            @JsonProperty("job_id") String jobId,
            @JsonProperty("job_name") String jobName,
            @JsonProperty("cited") Boolean cited,
            @JsonProperty("bindings") List<String> bindings) {
    }
}
