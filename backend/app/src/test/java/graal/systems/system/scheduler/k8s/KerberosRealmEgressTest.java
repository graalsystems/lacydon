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
 * ADR 0114, lot K2 (PR 3), revue sécurité de #941 n° 2 : les KDC d'un realm DÉCLARÉ sont une destination que choisit le
 * locataire — la forme relue au lancement, le nom résolu, chaque adresse passée à la politique de destination
 * ({@code graal.connections.allowed-cidrs}), un {@code /32} par adresse.
 */
class KerberosRealmEgressTest {

    private static final Function<String, RuntimeException> REFUSAL = m -> StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(m);

    private static KerberosRealmEgress.Resolver dns(Map<String, String> table) {
        return host -> {
            // Revue K2/K4 (mineur 4) : un nom est résolu ABSOLU (point final), une IPv4 littérale telle quelle.
            if (!KerberosKdcs.strictIpv4(host) && !host.endsWith(".")) {
                throw new AssertionError("résolu sans point final (domaines de recherche) : " + host);
            }
            String ip = table.get(host.endsWith(".") ? host.substring(0, host.length() - 1) : host);
            if (ip == null) {
                throw new UnknownHostException(host);
            }
            return new InetAddress[]{InetAddress.getByName(ip)};
        };
    }

    @Test
    @DisplayName("adresse publique : /32 sur le port du KDC (88 par défaut) ; une IPv4 littérale aussi")
    void publicKdcIsOpened() {
        List<Map<String, Object>> egress = KerberosRealmEgress.resolve(Set.of("dc1.ad.acme.fr:88"), DestinationPolicy.STRICT, REFUSAL,
                dns(Map.of("dc1.ad.acme.fr", "203.0.113.10")));
        assertThat(egress).containsExactly(Map.of("cidr", "203.0.113.10/32", "ports", List.of(88)));
        assertThat(KerberosRealmEgress.resolve(Set.of("198.51.100.7:750"), DestinationPolicy.STRICT, REFUSAL, dns(Map.of("198.51.100.7", "198.51.100.7"))))
                .containsExactly(Map.of("cidr", "198.51.100.7/32", "ports", List.of(750)));
    }

    @Test
    @DisplayName("un nom qui RÉSOUT vers la boucle locale, le lien local (métadonnées), une adresse privée ou CGNAT : refusé sans allowed-cidrs")
    void resolvedAddressesAreCheckedByThePolicy() {
        for (String ip : List.of("127.0.0.1", "169.254.169.254", "10.42.0.17", "172.18.0.4", "192.168.1.1", "100.64.3.2", "0.0.0.0", "::1", "fd00::1")) {
            assertThatThrownBy(() -> KerberosRealmEgress.resolve(Set.of("dc1.ad.acme.fr:88"), DestinationPolicy.STRICT, REFUSAL,
                    dns(Map.of("dc1.ad.acme.fr", ip))))
                    .as(ip).isInstanceOf(InternalException.class).hasMessageContaining("RUN_CONNECTION_INVALID").hasMessageContaining("refused address");
        }
    }

    @Test
    @DisplayName("allowed-cidrs (geste de l'exploitant) ouvre une plage privée — jamais la boucle locale ni le lien local, même listés")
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
    @DisplayName("la forme relue au lancement : adresse déguisée (0x7f.1, 0x7f000001, 2130706433, 0xa9.0xfe.0xa9.0xfe), nom du cluster, localhost → refusés AVANT toute résolution")
    void disguisedAddressesAndClusterNamesAreRefusedBeforeResolution() {
        KerberosRealmEgress.Resolver never = host -> {
            throw new AssertionError("résolu : " + host);
        };
        for (String kdc : List.of("0x7f.1:88", "0x7f000001:88", "2130706433:88", "0xa9.0xfe.0xa9.0xfe:88", "127.1:88", "dc.0x10:88",
                "dc.client-ad.svc.cluster.local:88", "dc.client-ad.svc:88", "localhost:88", "dc.local:88",
                // Revue K2/K4 (mineur 4) : nom court (domaines de recherche) et nom de pod par les domaines de recherche.
                "kdc:88", "kdc.:88", "10-42-0-5.client-ad.pod:88")) {
            assertThatThrownBy(() -> KerberosRealmEgress.resolve(Set.of(kdc), DestinationPolicy.STRICT, REFUSAL, never))
                    .as(kdc).isInstanceOf(InternalException.class).hasMessageContaining("is refused");
        }
        assertThatThrownBy(() -> KerberosRealmEgress.resolve(Set.of("dc1.absent.fr:88"), DestinationPolicy.STRICT, REFUSAL, dns(Map.of())))
                .isInstanceOf(InternalException.class).hasMessageContaining("does not resolve");
    }

    @Test
    @DisplayName("revue K2/K4 (mineur 4) : une adresse des pods ou services du cluster est refusée MÊME ouverte par allowed-cidrs ; réglable, `none` pour le banc")
    void clusterAddressesAreRefusedEvenWhenAllowedCidrsOpenThem() {
        DestinationPolicy wide = DestinationPolicy.of("10.0.0.0/8");
        for (String ip : List.of("10.42.0.17", "10.43.0.10")) {
            assertThatThrownBy(() -> KerberosRealmEgress.resolve(Set.of("dc1.ad.acme.fr:88"), wide, REFUSAL, dns(Map.of("dc1.ad.acme.fr", ip))))
                    .as(ip).isInstanceOf(InternalException.class).hasMessageContaining("address of the cluster");
        }
        // Une adresse IPv4 LITTÉRALE dans les pods : même refus.
        assertThatThrownBy(() -> KerberosRealmEgress.resolve(Set.of("10.42.3.4:88"), wide, REFUSAL, dns(Map.of("10.42.3.4", "10.42.3.4"))))
                .hasMessageContaining("address of the cluster");
        // Hors des CIDR du cluster, la plage ouverte par l'exploitant passe.
        assertThat(KerberosRealmEgress.resolve(Set.of("dc1.ad.acme.fr:88"), wide, REFUSAL, dns(Map.of("dc1.ad.acme.fr", "10.20.0.17")))).hasSize(1);
        // Un cluster Cilium (cluster-pool 10.0.0.0/8) : réglé, tout 10/8 est refusé.
        assertThatThrownBy(() -> KerberosRealmEgress.resolve(Set.of("dc1.ad.acme.fr:88"), wide, KerberosKdcs.clusterAddresses("10.0.0.0/8"), REFUSAL,
                dns(Map.of("dc1.ad.acme.fr", "10.20.0.17")))).hasMessageContaining("address of the cluster");
        // `none` (banc) : le pod du DC est joignable si allowed-cidrs l'ouvre.
        assertThat(KerberosRealmEgress.resolve(Set.of("dc1.ad.acme.fr:88"), wide, KerberosKdcs.clusterAddresses("none"), REFUSAL,
                dns(Map.of("dc1.ad.acme.fr", "10.42.0.17")))).hasSize(1);
        assertThat(KerberosKdcs.clusterAddresses(" ").test(java.net.InetAddress.getLoopbackAddress())).isFalse();
        assertThatThrownBy(() -> KerberosKdcs.clusterAddresses("pas-une-plage")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("KerberosKdcs : la même forme à l'écriture d'un realm et des kerberos_kdcs d'une connexion (adresse déguisée)")
    void theFormIsSharedWithTheWrites() {
        assertThat(KerberosKdcs.disguisedAddress("0x7f.1")).isTrue();
        assertThat(KerberosKdcs.disguisedAddress("0X7F000001")).isTrue();
        assertThat(KerberosKdcs.disguisedAddress("2130706433")).isTrue();
        assertThat(KerberosKdcs.disguisedAddress("010.0.0.1")).as("octal").isTrue();
        assertThat(KerberosKdcs.disguisedAddress("10.20.0.5")).as("IPv4 stricte").isFalse();
        assertThat(KerberosKdcs.disguisedAddress("dc1.ad.acme.fr")).isFalse();
        assertThat(KerberosKdcs.disguisedAddress("dc.client-ad.svc.cluster.local")).isFalse();
        assertThat(KerberosKdcs.disguisedAddress("dc.0xfr")).as("une étiquette qui n'est pas que de l'hexadécimal").isFalse();
        assertThat(KerberosKdcs.problem("dc1.ad.acme.fr:88")).isNull();
        assertThat(KerberosKdcs.problem("127.0.0.1")).contains("loopback");
        assertThat(KerberosKdcs.problem("169.254.169.254:88")).contains("link-local");
        assertThat(KerberosKdcs.problem("kdc:88")).contains("fully qualified");
        assertThat(KerberosKdcs.problem("dc.client-ad.pod")).contains("*.pod");
        assertThat(KerberosKdcs.problem("198.51.100.7")).isNull();
    }
}
