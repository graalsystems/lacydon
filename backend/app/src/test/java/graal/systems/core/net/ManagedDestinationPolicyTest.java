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

/** La destination d'un entrepôt GÉRÉ (ADR 0100) : {@code <service>.<namespace>.svc} seulement, jamais une boucle locale. */
class ManagedDestinationPolicyTest {

    private static DestinationPolicy.Resolver resolving(String ip) {
        return host -> new InetAddress[]{InetAddress.getByName(ip)};
    }

    @Test
    @DisplayName("un Service du cluster résolu en ClusterIP privée passe")
    void aClusterServiceIsAccepted() {
        assertThat(DestinationPolicy.MANAGED.check("dw-abc.equipe-data.svc", resolving("10.43.0.12"))).isEqualTo("dw-abc.equipe-data.svc");
    }

    @Test
    @DisplayName("hôtes externes, adresses littérales, localhost et autres formes : refusés")
    void otherHostsAreRefused() {
        for (String host : new String[]{"example.com", "dw.equipe-data.svc.cluster.local", "10.0.0.1", "localhost", "a.b.c.svc", "dw.svc", "", "../x.ns.svc"}) {
            assertThatThrownBy(() -> DestinationPolicy.MANAGED.check(host, resolving("10.43.0.12")))
                    .as(host).isInstanceOf(DestinationPolicy.RefusedDestinationException.class);
        }
        assertThatThrownBy(() -> DestinationPolicy.MANAGED.check(null, resolving("10.43.0.12")))
                .isInstanceOf(DestinationPolicy.RefusedDestinationException.class);
    }

    @Test
    @DisplayName("un nom qui se résout en boucle locale, toute adresse, lien local ou multicast : refusé")
    void forbiddenResolutionsAreRefused() {
        for (String ip : new String[]{"127.0.0.1", "0.0.0.0", "169.254.169.254", "224.0.0.1", "::1"}) {
            assertThatThrownBy(() -> DestinationPolicy.MANAGED.check("dw-abc.equipe-data.svc", resolving(ip)))
                    .as(ip).isInstanceOf(DestinationPolicy.RefusedDestinationException.class);
        }
    }

    @Test
    @DisplayName("un nom qui ne se résout pas : refusé")
    void anUnresolvableNameIsRefused() {
        assertThatThrownBy(() -> DestinationPolicy.MANAGED.check("dw-abc.equipe-data.svc", host -> {
            throw new java.net.UnknownHostException(host);
        })).isInstanceOf(DestinationPolicy.RefusedDestinationException.class);
    }

    @Test
    @DisplayName("la politique stricte ordinaire refuse toujours ce même Service (ClusterIP privée)")
    void strictStillRefusesAPrivateAddress() {
        assertThatThrownBy(() -> DestinationPolicy.STRICT.check("dw-abc.equipe-data.svc", resolving("10.43.0.12")))
                .isInstanceOf(DestinationPolicy.RefusedDestinationException.class);
    }

    @Test
    @DisplayName("liée à son Service : seul dw-<sig>.<namespace>.svc de CET entrepôt passe ; namespace de la plateforme, graal-run, kube-* refusés")
    void aBoundPolicyAcceptsOnlyItsOwnService() {
        DestinationPolicy policy = DestinationPolicy.managed("dw-mine", n -> n.equals("graal") || n.equals("graal-run") || n.startsWith("kube-"));
        assertThat(policy.check("dw-mine.equipe-data.svc", resolving("10.43.0.12"))).isEqualTo("dw-mine.equipe-data.svc");
        for (String host : new String[]{"dw-other.equipe-data.svc", "postgres.equipe-data.svc", "dw-mine.graal.svc", "dw-mine.graal-run.svc", "dw-mine.kube-system.svc"}) {
            assertThatThrownBy(() -> policy.check(host, resolving("10.43.0.12")))
                    .as(host).isInstanceOf(DestinationPolicy.RefusedDestinationException.class);
        }
    }
}
