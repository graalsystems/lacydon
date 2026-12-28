package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.system.Endpoint;
import graal.systems.system.Project;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The checks of a serving endpoint (F7.4, ADR 0063), before the cluster and before any write. */
class EndpointManagerChecksTest {

    private static Project project() {
        Project project = new Project();
        project.setId("p1");
        return project;
    }

    private static Endpoint valid() {
        Endpoint endpoint = new Endpoint();
        endpoint.setName("prevision");
        endpoint.setType("mlflow");
        endpoint.setModelId("p1.prevision");
        endpoint.setModelVersion("3");
        endpoint.setInfrastructureId("infra");
        endpoint.setInstanceType("standard");
        return endpoint;
    }

    private static Endpoint with(Consumer<Endpoint> change) {
        Endpoint endpoint = valid();
        change.accept(endpoint);
        return endpoint;
    }

    private static String code(Mono<Void> check) {
        try {
            check.block();
        } catch (InternalException e) {
            return e.getError().getCode();
        }
        return null;
    }

    @Test
    @DisplayName("creation: every field required, replicas from 0 to 10, the model from the endpoint's project")
    void creationChecks() {
        assertThat(code(EndpointManager.checkCreation(project(), valid()))).isNull();
        assertThat(code(EndpointManager.checkCreation(project(), with(e -> e.setReplicas(0))))).isNull();
        assertThat(code(EndpointManager.checkCreation(project(), with(e -> e.setReplicas(10))))).isNull();
        for (Consumer<Endpoint> missing : java.util.List.<Consumer<Endpoint>>of(e -> e.setName(" "), e -> e.setType(null),
                e -> e.setModelId(""), e -> e.setModelVersion(null), e -> e.setInfrastructureId(null), e -> e.setInstanceType(""))) {
            assertThat(code(EndpointManager.checkCreation(project(), with(missing)))).isEqualTo("MISSING_PARAMETER");
        }
        assertThat(code(EndpointManager.checkCreation(project(), with(e -> e.setReplicas(11))))).isEqualTo("WRONG_TYPE_PARAMETER");
        assertThat(code(EndpointManager.checkCreation(project(), with(e -> e.setReplicas(-1))))).isEqualTo("WRONG_TYPE_PARAMETER");
        // `p10.x` does not start with `p1.`: the prefix includes the dot.
        assertThat(code(EndpointManager.checkCreation(project(), with(e -> e.setModelId("p10.prevision"))))).isEqualTo("ENDPOINT_INVALID");
        assertThat(code(EndpointManager.checkCreation(project(), with(e -> e.setModelId("other.prevision"))))).isEqualTo("ENDPOINT_INVALID");
    }

    @Test
    @DisplayName("update: model, version, type, infrastructure and instance type immutable; a name of 255 characters at most, no U+0000; replicas from 0 to 10")
    void updateChecks() {
        Endpoint old = with(e -> e.setReplicas(1));
        assertThat(code(EndpointManager.checkUpdate(old, with(e -> e.setReplicas(0))))).isNull();
        assertThat(code(EndpointManager.checkUpdate(old, with(e -> {
            e.setReplicas(3);
            e.setName("renamed");
            e.setDescription("ok");
        })))).isNull();
        for (Consumer<Endpoint> change : java.util.List.<Consumer<Endpoint>>of(e -> e.setModelId("p1.other"), e -> e.setModelVersion("4"),
                e -> e.setType("sklearn"), e -> e.setInfrastructureId("other"), e -> e.setInstanceType("large"))) {
            Endpoint changed = with(change.andThen(e -> e.setReplicas(1)));
            assertThat(code(EndpointManager.checkUpdate(old, changed))).isEqualTo("ENDPOINT_INVALID");
        }
        for (String name : java.util.Arrays.asList(null, "n".repeat(256), "a\0b")) {
            assertThat(code(EndpointManager.checkUpdate(old, with(e -> e.setName(name))))).as(String.valueOf(name)).isEqualTo("ENDPOINT_INVALID");
        }
        assertThat(code(EndpointManager.checkUpdate(old, with(e -> e.setDescription("a\0b"))))).isEqualTo("ENDPOINT_INVALID");
        assertThat(code(EndpointManager.checkUpdate(old, with(e -> {
            e.setReplicas(1);
            e.setName("n".repeat(255));
        })))).isNull();
        assertThat(code(EndpointManager.checkUpdate(old, with(e -> e.setReplicas(11))))).isEqualTo("WRONG_TYPE_PARAMETER");
        assertThatThrownBy(() -> EndpointManager.checkUpdate(old, with(e -> e.setReplicas(null))).block()).isInstanceOf(InternalException.class);
    }
}
