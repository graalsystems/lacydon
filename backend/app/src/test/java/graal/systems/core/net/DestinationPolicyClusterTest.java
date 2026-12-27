package graal.systems.core.net;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What an exception of the operator opens when it is wider than the ranges of the cluster. */
class DestinationPolicyClusterTest {

    @AfterEach
    void defaults() {
        DestinationPolicy.cluster(null);
    }

    private static void opens(String allowed, String... addresses) {
        assertThat(Arrays.stream(addresses).filter(a -> !passes(DestinationPolicy.of(allowed), a))).as(allowed + " should open").isEmpty();
    }

    private static void leavesClosed(String allowed, String... addresses) {
        assertThat(Arrays.stream(addresses).filter(a -> passes(DestinationPolicy.of(allowed), a))).as(allowed + " should not open").isEmpty();
    }

    /** The two questions callers ask: a host, or an address already resolved. */
    private static boolean passes(DestinationPolicy policy, String address) {
        try {
            InetAddress resolved = InetAddress.getByName(address);
            boolean allowed = policy.allows(resolved);
            try {
                policy.check("db.example", name -> new InetAddress[]{resolved});
                assertThat(allowed).as(address).isTrue();
            } catch (DestinationPolicy.RefusedDestinationException e) {
                assertThat(allowed).as(address).isFalse();
            }
            return allowed;
        } catch (java.net.UnknownHostException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @Test
    @DisplayName("a range wider than those of the cluster opens what is around it, not its pods and services")
    void wider() {
        opens("10.0.0.0/8", "10.20.3.4", "10.41.255.255", "10.44.0.0");
        leavesClosed("10.0.0.0/8", "10.42.0.0", "10.42.7.9", "10.43.0.1", "10.43.255.255");
        leavesClosed("10.42.0.0/15", "10.42.7.9", "10.43.0.1");
        leavesClosed("2001:cafe::/32", "2001:cafe:42::9", "2001:cafe:43::1");
    }

    @Test
    @DisplayName("a range written inside those of the cluster opens it, next to a wider one or not")
    void inside() {
        opens("10.42.7.9/32", "10.42.7.9");
        opens("10.42.7.9", "10.42.7.9");
        opens("10.42.0.0/16", "10.42.7.9");
        opens("10.0.0.0/8,10.42.7.0/24", "10.20.3.4", "10.42.7.9");
        leavesClosed("10.0.0.0/8,10.42.7.0/24", "10.42.8.9", "10.43.0.1");
        opens("2001:cafe:42::/64", "2001:cafe:42::9");
    }

    @Test
    @DisplayName("the addresses of the cluster are refused without any exception, even those that look public")
    void lookPublic() {
        leavesClosed("", "10.42.7.9", "2001:cafe:42::9", "2001:cafe:43::1");
        opens("", "2001:cafe:44::1", "203.0.113.7");
        DestinationPolicy.cluster("203.0.113.0/24");
        leavesClosed("10.0.0.0/8", "203.0.113.7");
    }

    @Test
    @DisplayName("the ranges of another cluster, or none: for the policies already made too")
    void configured() throws Exception {
        DestinationPolicy made = DestinationPolicy.of("10.0.0.0/8");
        DestinationPolicy.cluster("10.244.0.0/16, 10.96.0.0/12");
        assertThat(made.allows(InetAddress.getByName("10.244.1.1"))).isFalse();
        assertThat(made.allows(InetAddress.getByName("10.111.1.1"))).isFalse();
        assertThat(made.allows(InetAddress.getByName("10.42.1.1"))).isTrue();
        DestinationPolicy.cluster("10.0.0.0/8,10.96.0.0/12");
        assertThat(made.allows(InetAddress.getByName("10.42.1.1"))).as("the range of the pods itself").isTrue();
        assertThat(made.allows(InetAddress.getByName("10.111.1.1"))).as("the services, a range inside it").isFalse();
        DestinationPolicy.cluster("none");
        assertThat(made.allows(InetAddress.getByName("10.244.1.1"))).isTrue();
        DestinationPolicy.cluster(" ");
        assertThat(made.allows(InetAddress.getByName("10.42.1.1"))).as("empty: the default").isFalse();
        assertThatThrownBy(() -> DestinationPolicy.cluster("10.42.0.0/33")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("graal.kerberos.cluster-cidrs");
    }

    @Test
    @DisplayName("the exceptions that the operator is told about: wider than a range of the cluster, and only those")
    void told() {
        assertThat(DestinationPolicy.of("10.0.0.0/8, 10.42.0.0/16,10.43.0.7/32,10.20.0.0/16,192.168.0.0/16").widerThanTheCluster())
                .containsExactly("10.0.0.0/8");
        assertThat(DestinationPolicy.STRICT.widerThanTheCluster()).isEmpty();
    }
}
