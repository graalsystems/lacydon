package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.system.StandardErrorCodes;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR 0083, lot L0: the API refuses a reserved key or a value that would go outside the label. */
class UserLabelsTest {

    private static Metadata with(String key, Object value) {
        Metadata metadata = new Metadata();
        metadata.set(key, value);
        return metadata;
    }

    private static String refusal(String key, Object value) {
        var e = UserLabels.check(with(key, value), StandardErrorCodes.JOB_INVALID);
        return e == null ? null : e.getMessage();
    }

    @Test
    void platformLabelsAreReservedWhateverTheCase() {
        for (String key : List.of("tenant_id", "RUN_ID", "Pod_Type", "graal.systems/run-id", "app.kubernetes.io/name",
                "node-role.kubernetes.io/control-plane", "x.k8s.io/y")) {
            assertThat(refusal("labels", Map.of(key, "v"))).as(key).contains("reserved");
        }
    }

    @Test
    void aValueOrAKeyThatLeavesTheLabelIsRefused() {
        assertThat(refusal("labels", Map.of("team", "data\n        graal.systems/run-id: other"))).contains("invalid value");
        assertThat(refusal("affinity", Map.of("k", "v\n      serviceAccountName: x"))).contains("invalid value");
        assertThat(refusal("labels", Map.of("team", "a".repeat(64)))).contains("invalid value");
        assertThat(refusal("labels", Map.of("a\nb", "v"))).contains("invalid key");
        assertThat(refusal("labels", Map.of("Bad_Prefix/x", "v"))).contains("invalid key");
        assertThat(refusal("toleration", Map.of("k", Map.of("nested", "v")))).contains("invalid value");
    }

    @Test
    void ordinaryLabelsPass() {
        assertThat(refusal("labels", Map.of("team", "data", "cost", 12, "critical", true, "empty", "",
                "example.com/owner", "client360"))).isNull();
        assertThat(refusal("affinity", Map.of("graal.systems/pool", "compute", "kubernetes.io/hostname", "n1"))).isNull();
        assertThat(refusal("toleration", Map.of("graal.systems/dedie", "oui"))).isNull();
        assertThat(UserLabels.check(null, StandardErrorCodes.JOB_INVALID)).isNull();
        assertThat(UserLabels.check(new Metadata(), StandardErrorCodes.JOB_INVALID)).isNull();
    }

    @Test
    void aNonObjectIsRefused() {
        assertThat(refusal("labels", "team=data")).contains("metadata.labels must be an object");
    }

    @Test
    void verifyIsLazyAndFails() {
        StepVerifier.create(UserLabels.verify(with("labels", Map.of("tenant_id", "other")), StandardErrorCodes.JOB_INVALID))
                .expectErrorSatisfies(e -> assertThat(e.getMessage()).contains("reserved"))
                .verify();
        StepVerifier.create(UserLabels.verify(with("labels", Map.of("team", "data")), StandardErrorCodes.JOB_INVALID))
                .verifyComplete();
    }
}
