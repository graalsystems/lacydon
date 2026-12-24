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

import java.util.List;

/**
 * What the kubeconfig of an infrastructure allows graal in its execution namespace
 * ({@code POST /infrastructures/{infrastructureId}/check}, 2026-10-23).
 *
 * <p>Each permission is asked of the apiserver by a {@code SelfSubjectAccessReview} in the effective
 * namespace; the ServiceAccount of the run pods ({@code graal.run.service-account}) is looked up by a
 * real {@code GET}. {@code ready} = all the {@code required} permissions are granted.</p>
 *
 * @param namespace the effective namespace (that of the target, otherwise {@code graal.run.namespace})
 * @param server    the address of the apiserver reached
 * @param checks    one result per (verb, resource)
 * @param ready     true if all the required permissions are granted
 */
public record InfrastructureCheck(String namespace, String server, List<Check> checks, boolean ready) {

    /**
     * A checked permission.
     *
     * @param verb     the Kubernetes verb ({@code create}, {@code get}…)
     * @param resource the resource, subresource included ({@code pods/log})
     * @param group    the API group ({@code ""} for the core group)
     * @param allowed  granted by the apiserver (or, for the ServiceAccount, found)
     * @param required required for {@code ready}; otherwise informative (workspaces, capacity)
     * @param name     the name of the targeted object, for the ServiceAccount only (absent otherwise)
     * @param reason   the reason of a refusal when the apiserver gives one, or "absent" (absent otherwise)
     */
    public record Check(String verb, String resource, String group, boolean allowed, boolean required,
                        @JsonInclude(JsonInclude.Include.NON_EMPTY) String name,
                        @JsonInclude(JsonInclude.Include.NON_EMPTY) String reason) {
    }

    public InfrastructureCheck {
        checks = checks == null ? List.of() : List.copyOf(checks);
    }

    /** The refused required permissions, in the form {@code verb resource[.group]}: the text of the 400. */
    public List<String> missing() {
        return this.checks.stream()
                .filter(c -> c.required() && !c.allowed())
                .map(c -> c.verb() + " " + c.resource() + (c.group() == null || c.group().isEmpty() ? "" : "." + c.group())
                        + (c.name() == null ? "" : " " + c.name()) + (c.reason() == null ? "" : " (" + c.reason() + ")"))
                .toList();
    }

    /** True if all the required permissions are granted. */
    public static boolean allRequiredAllowed(List<Check> checks) {
        return checks.stream().filter(Check::required).allMatch(Check::allowed);
    }
}
