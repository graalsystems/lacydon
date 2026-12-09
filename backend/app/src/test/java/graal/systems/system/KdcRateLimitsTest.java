package graal.systems.system;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Lot KG2c : débits de {@code me/*} et du relais KKDCP, compartiment de l'adresse ({@code X-Real-IP}), krb5.conf du relais. */
class KdcRateLimitsTest {

    @Test
    @DisplayName("me/* : N appels par (locataire, sub) puis refus ; un autre sub ou un autre locataire a son propre compte")
    void me() {
        KdcRateLimits limits = new KdcRateLimits(3, 10, 10, 10);
        for (int i = 0; i < 3; i++) {
            assertThat(limits.admitMe("t", "alice")).isTrue();
        }
        assertThat(limits.admitMe("t", "alice")).isFalse();
        assertThat(limits.admitMe("t", "bob")).isTrue();
        assertThat(limits.admitMe("u", "alice")).isTrue();
    }

    @Test
    @DisplayName("relais : par adresse ; puis par proxyId CONNU ; les inconnus dans un budget à part — un balayage ne mange pas celui des KDC servis")
    void proxy() {
        KdcRateLimits limits = new KdcRateLimits(1, 2, 3, 4);
        assertThat(limits.admitClient("1.1.1.1")).isTrue();
        assertThat(limits.admitClient("1.1.1.1")).isTrue();
        assertThat(limits.admitClient("1.1.1.1")).isFalse();
        assertThat(limits.admitClient("2.2.2.2")).isTrue();
        for (int i = 0; i < 4; i++) {
            assertThat(limits.admitUnknown()).isTrue();
        }
        assertThat(limits.admitUnknown()).isFalse();
        for (int i = 0; i < 3; i++) {
            assertThat(limits.admitKdc("p")).as("the unknown ones never consume a known KDC's budget").isTrue();
        }
        assertThat(limits.admitKdc("p")).isFalse();
        assertThat(limits.admitKdc("q")).isTrue();
        assertThatThrownBy(() -> new KdcRateLimits(0, 1, 1, 1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("X-Real-IP : IPv4 telle quelle, IPv6 par son /56, IPv4 mappée comme l'IPv4 ; absente ou illisible : un seul compartiment")
    void clientKey() {
        assertThat(KdcRateLimits.clientKey("203.0.113.7")).isEqualTo("203.0.113.7");
        assertThat(KdcRateLimits.clientKey("2001:db8:1:2:3:4:5:6")).isEqualTo(KdcRateLimits.clientKey("2001:db8:1:ff:ffff::1")).endsWith("/56")
                .isNotEqualTo(KdcRateLimits.clientKey("2001:db8:1:300::1"));
        assertThat(KdcRateLimits.clientKey("::ffff:203.0.113.7")).isEqualTo("203.0.113.7");
        assertThat(KdcRateLimits.clientKey(null)).isEqualTo(KdcRateLimits.UNIDENTIFIED);
        assertThat(KdcRateLimits.clientKey("1.2.3.4, 5.6.7.8")).isEqualTo(KdcRateLimits.UNIDENTIFIED);
        assertThat(KdcRateLimits.clientKey("example.com")).isEqualTo(KdcRateLimits.UNIDENTIFIED);
    }

    @Test
    @DisplayName("krb5.conf : avec le relais, kdc = https://…/api/v1/kerberos/kdcproxy/<id> à la place du KDC du cluster ; une URL hors règle est refusée")
    void krb5ConfWithTheProxy() {
        String proxy = "https://app.graal.test/api/v1/kerberos/kdcproxy/" + "0123456789abcdef".repeat(2);
        String conf = KerberosUserSso.krb5Conf("ACME.GRAAL", "kdc-x.ns.svc.cluster.local:88", proxy);
        assertThat(conf).contains("        kdc = " + proxy + "\n").doesNotContain("svc.cluster.local");
        assertThat(conf).contains("pkinit_anchors = FILE:" + KerberosUserSso.ANCHORS_PLACEHOLDER);
        assertThat(KerberosUserSso.krb5Conf("ACME.GRAAL", "kdc-x.ns.svc.cluster.local:88")).contains("kdc = kdc-x.ns.svc.cluster.local:88");
        assertThatThrownBy(() -> KerberosUserSso.krb5Conf("ACME.GRAAL", null, "https://evil.test/x\n    admin_server = evil"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KerberosUserSso.krb5Conf("ACME.GRAAL", null, "http://app.graal.test/api/v1/kerberos/kdcproxy/" + "0".repeat(32)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
