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

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Lot KG3 : les règles pures des confiances (partenaire admis, fragment de krb5.conf des clients de l'AD, entrée de l'image). */
class KerberosTrustsTest {

    @Test
    @DisplayName("partenaire : un realm en MAJUSCULES, jamais celui du KDC ; le motif ne renvoie jamais la valeur")
    void partnerRules() {
        assertThat(KerberosTrusts.partnerProblem("ACME.GRAAL", "AD.ACME.FR")).isNull();
        assertThat(KerberosTrusts.partnerProblem("ACME.GRAAL", "CORP-2.ACME.FR")).isNull();
        for (String refused : List.of("", " ", "ad.acme.fr", "AD ACME", "AD.ACME.FR\n", "-AD.ACME", "AD/ACME", "AD@ACME", "A".repeat(64),
                "AD..ACME", "AD.", ".AD", "AD-.ACME", "AD.-ACME", "GRAAL", "OTHER-TENANT.GRAAL", "X.Y.GRAAL")) {
            String problem = KerberosTrusts.partnerProblem("ACME.GRAAL", refused);
            assertThat(problem).as(refused).isNotNull();
        }
        assertThat(KerberosTrusts.partnerProblem("ACME.GRAAL", null)).isEqualTo("partner_realm is required");
        assertThat(KerberosTrusts.partnerProblem("ACME.GRAAL", "ACME.GRAAL")).contains("realm of the managed KDC");
        assertThat(KerberosTrusts.partnerProblem("ACME.GRAAL", "evil\nvalue")).doesNotContain("evil");
        assertThat(KerberosTrusts.principal("ACME.GRAAL", "AD.ACME.FR")).isEqualTo("krbtgt/ACME.GRAAL@AD.ACME.FR");
    }

    @Test
    @DisplayName("fragment des clients de l'AD : le realm géré et son KDC dans le cluster (jamais le relais), [capaths] direct, ni DNS ni secret")
    void partnerKrb5Conf() {
        String inside = KerberosTrusts.partnerKrb5Conf("ACME.GRAAL", "AD.ACME.FR", "kdc-abc.tenant-acme.svc.cluster.local:88");
        assertThat(inside).contains("[realms]\n    ACME.GRAAL = {\n        kdc = kdc-abc.tenant-acme.svc.cluster.local:88\n    }\n")
                .contains("[capaths]\n    AD.ACME.FR = {\n        ACME.GRAAL = .\n    }\n")
                .contains("ONE-WAY").contains("MERGE")
                .doesNotContain("[libdefaults]").doesNotContain("include").doesNotContain("[domain_realm]\n").doesNotContain("kdcproxy");
        assertThatThrownBy(() -> KerberosTrusts.partnerKrb5Conf("ACME.GRAAL", "ACME.GRAAL", "kdc:88")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KerberosTrusts.partnerKrb5Conf("ACME.GRAAL", "AD.ACME.FR", "kdc:88\n[x]")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KerberosTrusts.partnerKrb5Conf("ACME.GRAAL", "AD.ACME.FR", "https://x/api/v1/kerberos/kdcproxy/0a1b2c3d4e5f60718293a4b5c6d7e8f9"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("entrée de l'image : PARTENAIRE:in:kvno, ou :kvno-1 quand le précédent est gardé")
    void entry() {
        ManagedKdcTrust trust = new ManagedKdcTrust();
        trust.setPartnerRealm("AD.ACME.FR");
        trust.setKvno(1);
        assertThat(trust.entry()).isEqualTo("AD.ACME.FR:in:1");
        trust.setKvno(3);
        trust.setPreviousKvno(2);
        assertThat(trust.entry()).isEqualTo("AD.ACME.FR:in:3:2");
        assertThat(KerberosTrusts.ENCTYPES).containsExactly("aes256-cts-hmac-sha1-96", "aes128-cts-hmac-sha1-96");
    }
}
