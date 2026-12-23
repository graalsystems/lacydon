package graal.systems.core.net;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The destination of a MANAGED warehouse (ADR 0100): {@code <service>.<namespace>.svc} only, never a loopback. */
class ManagedDestinationPolicyTest {

    private static DestinationPolicy.Resolver resolving(String ip) {
        return host -> new InetAddress[]{InetAddress.getByName(ip)};
    }

    @Test
    @DisplayName("a cluster Service resolved to a private ClusterIP passes")
    void aClusterServiceIsAccepted() {
        assertThat(DestinationPolicy.MANAGED.check("dw-abc.team-data.svc", resolving("10.43.0.12"))).isEqualTo("dw-abc.team-data.svc");
    }

    @Test
    @DisplayName("external hosts, literal addresses, localhost and other forms: refused")
    void otherHostsAreRefused() {
        for (String host : new String[]{"example.com", "dw.team-data.svc.cluster.local", "10.0.0.1", "localhost", "a.b.c.svc", "dw.svc", "", "../x.ns.svc"}) {
            assertThatThrownBy(() -> DestinationPolicy.MANAGED.check(host, resolving("10.43.0.12")))
                    .as(host).isInstanceOf(DestinationPolicy.RefusedDestinationException.class);
        }
        assertThatThrownBy(() -> DestinationPolicy.MANAGED.check(null, resolving("10.43.0.12")))
                .isInstanceOf(DestinationPolicy.RefusedDestinationException.class);
    }

    @Test
    @DisplayName("a name that resolves to loopback, any address, link-local or multicast: refused")
    void forbiddenResolutionsAreRefused() {
        for (String ip : new String[]{"127.0.0.1", "0.0.0.0", "169.254.169.254", "224.0.0.1", "::1"}) {
            assertThatThrownBy(() -> DestinationPolicy.MANAGED.check("dw-abc.team-data.svc", resolving(ip)))
                    .as(ip).isInstanceOf(DestinationPolicy.RefusedDestinationException.class);
        }
    }

    @Test
    @DisplayName("a name that does not resolve: refused")
    void anUnresolvableNameIsRefused() {
        assertThatThrownBy(() -> DestinationPolicy.MANAGED.check("dw-abc.team-data.svc", host -> {
            throw new java.net.UnknownHostException(host);
        })).isInstanceOf(DestinationPolicy.RefusedDestinationException.class);
    }

    @Test
    @DisplayName("the ordinary strict policy still refuses this same Service (private ClusterIP)")
    void strictStillRefusesAPrivateAddress() {
        assertThatThrownBy(() -> DestinationPolicy.STRICT.check("dw-abc.team-data.svc", resolving("10.43.0.12")))
                .isInstanceOf(DestinationPolicy.RefusedDestinationException.class);
    }

    @Test
    @DisplayName("bound to its Service: only dw-<sig>.<namespace>.svc of THIS warehouse passes; platform namespace, graal-run, kube-* refused")
    void aBoundPolicyAcceptsOnlyItsOwnService() {
        DestinationPolicy policy = DestinationPolicy.managed("dw-mine", n -> n.equals("graal") || n.equals("graal-run") || n.startsWith("kube-"));
        assertThat(policy.check("dw-mine.team-data.svc", resolving("10.43.0.12"))).isEqualTo("dw-mine.team-data.svc");
        for (String host : new String[]{"dw-other.team-data.svc", "postgres.team-data.svc", "dw-mine.graal.svc", "dw-mine.graal-run.svc", "dw-mine.kube-system.svc"}) {
            assertThatThrownBy(() -> policy.check(host, resolving("10.43.0.12")))
                    .as(host).isInstanceOf(DestinationPolicy.RefusedDestinationException.class);
        }
    }
}
