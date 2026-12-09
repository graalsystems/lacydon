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
 * Les flux SORTANTS qu'une connexion de données ouvre aux runs des jobs qui la citent ({@code options.connections})
 * ou la lient ({@code options.connection_bindings}) — {@code GET /connections/egress-flows} (2026-11-06). C'est ce que
 * la NetworkPolicy (et la CiliumNetworkPolicy) d'un run de ces jobs ouvre, calculé par {@link RunConnections} comme
 * au lancement : rien d'autre, et rien de ce que portent les règles du pare-feu du locataire ({@code /firewall/rules}).
 *
 * @param refused la raison pour laquelle aucune règle ne peut être ouverte (un run qui la cite échoue en 400
 *                {@code RUN_CONNECTION_INVALID}) ; absente sinon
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

    /** Sorte d'une destination : hôte hors cluster, service du cluster, nom exact en 443 (Cilium), hôte épinglé. */
    public static final String HOST = "host";
    public static final String CLUSTER = "cluster";
    public static final String FQDN = "fqdn";
    public static final String PINNED = "pinned";

    /**
     * Une destination ouverte. {@code host} : l'hôte (sortes {@code host}, {@code fqdn}, {@code pinned}) ;
     * {@code namespace} : le namespace joint (sorte {@code cluster}, la règle porte sur lui et le port) ;
     * {@code address} : l'adresse épinglée (sorte {@code pinned}, egress /32).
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
     * Un job qui ouvre ce flux : {@code cited} s'il la cite dans {@code options.connections}, {@code bindings} les
     * rôles de ses liaisons ({@code source}, {@code destination}).
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record JobUse(
            @JsonProperty("job_id") String jobId,
            @JsonProperty("job_name") String jobName,
            @JsonProperty("cited") Boolean cited,
            @JsonProperty("bindings") List<String> bindings) {
    }
}
