package graal.systems.app.connections;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.net.DestinationPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.net.InetAddress;

import static org.assertj.core.api.Assertions.assertThat;

/** The settings of the installation reach every policy at startup. */
@ExtendWith(OutputCaptureExtension.class)
class ClusterRangesTest {

    private final ApplicationContextRunner graal = new ApplicationContextRunner().withUserConfiguration(ClusterRanges.class);

    @AfterEach
    void defaults() {
        DestinationPolicy.cluster(null);
    }

    @Test
    @DisplayName("the ranges of the cluster are those of the setting, and an exception wider than them is said in the log")
    void configured(CapturedOutput log) {
        this.graal.withPropertyValues("graal.kerberos.cluster-cidrs=10.244.0.0/16", "graal.connections.allowed-cidrs=10.0.0.0/8,10.244.7.0/24")
                .run(context -> {
                    DestinationPolicy wide = DestinationPolicy.of("10.0.0.0/8");
                    assertThat(wide.allows(InetAddress.getByName("10.244.1.1"))).isFalse();
                    assertThat(wide.allows(InetAddress.getByName("10.42.1.1"))).isTrue();
                });
        assertThat(log).contains("[10.0.0.0/8] does not open the pods and services of the cluster (10.244.0.0/16)");
    }

    @Test
    @DisplayName("without settings: the ranges of k3s and RKE2, and nothing to say")
    void defaultRanges(CapturedOutput log) {
        DestinationPolicy.cluster("none");
        this.graal.run(context -> assertThat(DestinationPolicy.of("10.0.0.0/8").allows(InetAddress.getByName("10.42.1.1"))).isFalse());
        assertThat(log).doesNotContain("allowed-cidrs");
    }

    @Test
    @DisplayName("a range that cannot be read stops the startup, and the message names the setting")
    void unreadable() {
        this.graal.withPropertyValues("graal.kerberos.cluster-cidrs=pods").run(context -> assertThat(context).getFailure()
                .rootCause().hasMessageStartingWith("graal.kerberos.cluster-cidrs"));
    }
}
