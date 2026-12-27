package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.KerberosKdcs;
import graal.systems.system.StandardErrorCodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0114, lot K2 (PR 3), security review of #941 no. 2: the KDCs of a DECLARED realm are a destination chosen by the
 * tenant — the shape reread at launch, the name resolved, each address passed through the destination policy
 * ({@code graal.connections.allowed-cidrs}), one {@code /32} per address.
 */
class KerberosRealmEgressTest {

    private static final Function<String, RuntimeException> REFUSAL = m -> StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(m);

    private static KerberosRealmEgress.Resolver dns(Map<String, String> table) {
        return host -> {
            // K2/K4 review (minor 4): a name is resolved ABSOLUTE (trailing dot), a literal IPv4 as is.
            if (!KerberosKdcs.strictIpv4(host) && !host.endsWith(".")) {
                throw new AssertionError("resolved without a trailing dot (search domains): " + host);
            }
            String ip = table.get(host.endsWith(".") ? host.substring(0, host.length() - 1) : host);
            if (ip == null) {
                throw new UnknownHostException(host);
            }
            return new InetAddress[]{InetAddress.getByName(ip)};
        };
    }

    @Test
    @DisplayName("public address: /32 on the KDC port (88 by default); a literal IPv4 too")
    void publicKdcIsOpened() {
        List<Map<String, Object>> egress = KerberosRealmEgress.resolve(Set.of("dc1.ad.acme.fr:88"), DestinationPolicy.STRICT, REFUSAL,
                dns(Map.of("dc1.ad.acme.fr", "203.0.113.10")));
        assertThat(egress).containsExactly(Map.of("cidr", "203.0.113.10/32", "ports", List.of(88)));
        assertThat(KerberosRealmEgress.resolve(Set.of("198.51.100.7:750"), DestinationPolicy.STRICT, REFUSAL, dns(Map.of("198.51.100.7", "198.51.100.7"))))
                .containsExactly(Map.of("cidr", "198.51.100.7/32", "ports", List.of(750)));
    }

    @Test
    @DisplayName("a name that RESOLVES to loopback, link-local (metadata), a private or CGNAT address: refused without allowed-cidrs")
    void resolvedAddressesAreCheckedByThePolicy() {
        for (String ip : List.of("127.0.0.1", "169.254.169.254", "10.42.0.17", "172.18.0.4", "192.168.1.1", "100.64.3.2", "0.0.0.0", "::1", "fd00::1")) {
            assertThatThrownBy(() -> KerberosRealmEgress.resolve(Set.of("dc1.ad.acme.fr:88"), DestinationPolicy.STRICT, REFUSAL,
                    dns(Map.of("dc1.ad.acme.fr", ip))))
                    .as(ip).isInstanceOf(InternalException.class).hasMessageContaining("RUN_CONNECTION_INVALID").hasMessageContaining("refused address");
        }
    }

    @Test
    @DisplayName("allowed-cidrs (operator action) opens a private range — never loopback or link-local, even if listed")
    void allowedCidrsOpenPrivateRangesOnly() {
        DestinationPolicy onPrem = DestinationPolicy.of("10.20.0.0/16,127.0.0.0/8,169.254.0.0/16");
        assertThat(KerberosRealmEgress.resolve(Set.of("dc1.ad.acme.fr:88"), onPrem, REFUSAL, dns(Map.of("dc1.ad.acme.fr", "10.20.0.17"))))
                .containsExactly(Map.of("cidr", "10.20.0.17/32", "ports", List.of(88)));
        for (String ip : List.of("127.0.0.1", "169.254.169.254", "10.21.0.1")) {
            assertThatThrownBy(() -> KerberosRealmEgress.resolve(Set.of("dc1.ad.acme.fr:88"), onPrem, REFUSAL, dns(Map.of("dc1.ad.acme.fr", ip))))
                    .as(ip).isInstanceOf(InternalException.class);
        }
    }

    @Test
    @DisplayName("the form reread at launch: disguised address (0x7f.1, 0x7f000001, 2130706433, 0xa9.0xfe.0xa9.0xfe), cluster name, localhost → refused BEFORE any resolution")
    void disguisedAddressesAndClusterNamesAreRefusedBeforeResolution() {
        KerberosRealmEgress.Resolver never = host -> {
            throw new AssertionError("resolved: " + host);
        };
        for (String kdc : List.of("0x7f.1:88", "0x7f000001:88", "2130706433:88", "0xa9.0xfe.0xa9.0xfe:88", "127.1:88", "dc.0x10:88",
                "dc.client-ad.svc.cluster.local:88", "dc.client-ad.svc:88", "localhost:88", "dc.local:88",
                // K2/K4 review (minor 4): short name (search domains) and pod name through the search domains.
                "kdc:88", "kdc.:88", "10-42-0-5.client-ad.pod:88")) {
            assertThatThrownBy(() -> KerberosRealmEgress.resolve(Set.of(kdc), DestinationPolicy.STRICT, REFUSAL, never))
                    .as(kdc).isInstanceOf(InternalException.class).hasMessageContaining("is refused");
        }
        assertThatThrownBy(() -> KerberosRealmEgress.resolve(Set.of("dc1.absent.fr:88"), DestinationPolicy.STRICT, REFUSAL, dns(Map.of())))
                .isInstanceOf(InternalException.class).hasMessageContaining("does not resolve");
    }

    @Test
    @DisplayName("K2/K4 review (minor 4): an address of the cluster's pods or services is refused EVEN if opened by allowed-cidrs; configurable, `none` for the test bench")
    void clusterAddressesAreRefusedEvenWhenAllowedCidrsOpenThem() {
        DestinationPolicy wide = DestinationPolicy.of("10.0.0.0/8");
        for (String ip : List.of("10.42.0.17", "10.43.0.10")) {
            assertThatThrownBy(() -> KerberosRealmEgress.resolve(Set.of("dc1.ad.acme.fr:88"), wide, REFUSAL, dns(Map.of("dc1.ad.acme.fr", ip))))
                    .as(ip).isInstanceOf(InternalException.class).hasMessageContaining("address of the cluster");
        }
        // A LITERAL IPv4 address within the pods: same refusal.
        assertThatThrownBy(() -> KerberosRealmEgress.resolve(Set.of("10.42.3.4:88"), wide, REFUSAL, dns(Map.of("10.42.3.4", "10.42.3.4"))))
                .hasMessageContaining("address of the cluster");
        // Outside the cluster's CIDRs, the range opened by the operator passes.
        assertThat(KerberosRealmEgress.resolve(Set.of("dc1.ad.acme.fr:88"), wide, REFUSAL, dns(Map.of("dc1.ad.acme.fr", "10.20.0.17")))).hasSize(1);
        // A Cilium cluster (cluster-pool 10.0.0.0/8): once configured, all of 10/8 is refused.
        assertThatThrownBy(() -> KerberosRealmEgress.resolve(Set.of("dc1.ad.acme.fr:88"), wide, KerberosKdcs.clusterAddresses("10.0.0.0/8"), REFUSAL,
                dns(Map.of("dc1.ad.acme.fr", "10.20.0.17")))).hasMessageContaining("address of the cluster");
        // `none` (test bench): the DC pod is reachable if allowed-cidrs opens it.
        assertThat(KerberosRealmEgress.resolve(Set.of("dc1.ad.acme.fr:88"), DestinationPolicy.of("10.42.0.0/16"), KerberosKdcs.clusterAddresses("none"), REFUSAL,
                dns(Map.of("dc1.ad.acme.fr", "10.42.0.17")))).hasSize(1);
        assertThat(KerberosKdcs.clusterAddresses(" ").test(java.net.InetAddress.getLoopbackAddress())).isFalse();
        assertThatThrownBy(() -> KerberosKdcs.clusterAddresses("not-a-range")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("KerberosKdcs: the same form when writing a realm and the kerberos_kdcs of a connection (disguised address)")
    void theFormIsSharedWithTheWrites() {
        assertThat(KerberosKdcs.disguisedAddress("0x7f.1")).isTrue();
        assertThat(KerberosKdcs.disguisedAddress("0X7F000001")).isTrue();
        assertThat(KerberosKdcs.disguisedAddress("2130706433")).isTrue();
        assertThat(KerberosKdcs.disguisedAddress("010.0.0.1")).as("octal").isTrue();
        assertThat(KerberosKdcs.disguisedAddress("10.20.0.5")).as("IPv4 strict").isFalse();
        assertThat(KerberosKdcs.disguisedAddress("dc1.ad.acme.fr")).isFalse();
        assertThat(KerberosKdcs.disguisedAddress("dc.client-ad.svc.cluster.local")).isFalse();
        assertThat(KerberosKdcs.disguisedAddress("dc.0xfr")).as("a label that is not only hexadecimal").isFalse();
        assertThat(KerberosKdcs.problem("dc1.ad.acme.fr:88")).isNull();
        assertThat(KerberosKdcs.problem("127.0.0.1")).contains("loopback");
        assertThat(KerberosKdcs.problem("169.254.169.254:88")).contains("link-local");
        assertThat(KerberosKdcs.problem("kdc:88")).contains("fully qualified");
        assertThat(KerberosKdcs.problem("dc.client-ad.pod")).contains("*.pod");
        assertThat(KerberosKdcs.problem("198.51.100.7")).isNull();
    }
}
