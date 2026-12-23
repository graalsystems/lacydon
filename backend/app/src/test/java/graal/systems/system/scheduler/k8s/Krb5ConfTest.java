package graal.systems.system.scheduler.k8s;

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

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR 0114, lot K2 (PR 3): a run's multi-realm {@code krb5.conf}, structured model ({@link Krb5Conf}). */
class Krb5ConfTest {

    @Test
    @DisplayName("multi-realm: ONE [realms] section, each realm once, the identity's first; a realm already rendered is not replaced")
    void oneRealmsSectionManyRealms() {
        Map<String, List<String>> more = new LinkedHashMap<>();
        more.put("ACME.GRAAL", List.of("kdc-abc.team-data.svc.cluster.local:88"));
        more.put("AD.ACME.FR", List.of("other.kdc.fr"));
        String conf = Krb5Conf.of("AD.ACME.FR", List.of("dc1.ad.acme.fr")).withRealms(more).render();
        assertThat(conf).containsOnlyOnce("[realms]").containsOnlyOnce("AD.ACME.FR = {").containsOnlyOnce("ACME.GRAAL = {")
                .contains("AD.ACME.FR = {\n    kdc = dc1.ad.acme.fr\n  }\n  ACME.GRAAL = {").doesNotContain("other.kdc.fr");
    }

    @Test
    @DisplayName("[domain_realm]: exact host or suffix .acme.fr (SUFFIX pattern); a malformed or injected suffix is refused")
    void domainRealmSuffix() {
        Map<String, String> mapping = new LinkedHashMap<>();
        mapping.put("nn.ad.acme.fr", "AD.ACME.FR");
        mapping.put(".ad.acme.fr", "AD.ACME.FR");
        assertThat(Krb5Conf.of("AD.ACME.FR", List.of("dc1.ad.acme.fr")).withDomainRealm(mapping).render())
                .contains("[domain_realm]\n  nn.ad.acme.fr = AD.ACME.FR\n  .ad.acme.fr = AD.ACME.FR\n");
        for (String bad : List.of(".", "..acme.fr", ".acme.fr\n[realms]", ".acme fr", ".Acme.fr", ".acme.fr.", ".-acme.fr", "*.acme.fr")) {
            assertThatThrownBy(() -> Krb5Conf.of("AD.ACME.FR", List.of("dc1")).withDomainRealm(Map.of(bad, "AD.ACME.FR")))
                    .as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("realm encryption types: AES only (sha1, sha2), in order; RC4, DES, unknown refused; empty: the default")
    void enctypesOfTheRealm() {
        assertThat(Krb5Conf.of("R", List.of("k")).withEnctypes(List.of("aes256-cts-hmac-sha384-192", "aes256-cts-hmac-sha1-96"), null).render())
                .contains("permitted_enctypes = aes256-cts-hmac-sha384-192 aes256-cts-hmac-sha1-96\n",
                        "default_tkt_enctypes = aes256-cts-hmac-sha384-192 aes256-cts-hmac-sha1-96\n",
                        "default_tgs_enctypes = aes256-cts-hmac-sha384-192 aes256-cts-hmac-sha1-96\n");
        assertThat(Krb5Conf.of("R", List.of("k")).withEnctypes(List.of(), null).render()).contains("permitted_enctypes = " + Krb5Conf.AES + "\n");
        for (String bad : List.of("arcfour-hmac", "rc4-hmac", "des3-cbc-sha1", "aes256-cts-hmac-sha1-96 rc4-hmac", "camellia256-cts-cmac")) {
            assertThatThrownBy(() -> Krb5Conf.of("R", List.of("k")).withEnctypes(List.of(bad), null)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("renew_lifetime and ticket_lifetime of the realm rendered in seconds; under 60 s refused")
    void lifetimes() {
        assertThat(Krb5Conf.of("R", List.of("k")).withTicketLifetime(Duration.ofHours(10)).withEnctypes(null, Duration.ofDays(7)).render())
                .contains("ticket_lifetime = 36000s\n", "renew_lifetime = 604800s\n");
        assertThatThrownBy(() -> Krb5Conf.of("R", List.of("k")).withEnctypes(null, Duration.ofSeconds(30))).isInstanceOf(IllegalArgumentException.class);
        assertThat(Krb5Conf.of("R", List.of("k")).render()).doesNotContain("renew_lifetime", "ticket_lifetime");
    }

    @Test
    @DisplayName("[capaths] of the identity's realm: direct path (.) or intermediate; an injected value is refused")
    void capaths() {
        Map<String, String> paths = new LinkedHashMap<>();
        paths.put("ACME.GRAAL", ".");
        paths.put("FILIALE.FR", "ACME.GRAAL");
        assertThat(Krb5Conf.of("AD.ACME.FR", List.of("dc1")).withCapaths(Map.of("AD.ACME.FR", paths)).render())
                .contains("[capaths]\n  AD.ACME.FR = {\n    ACME.GRAAL = .\n    FILIALE.FR = ACME.GRAAL\n  }\n");
        assertThatThrownBy(() -> Krb5Conf.of("AD.ACME.FR", List.of("dc1")).withCapaths(Map.of("AD.ACME.FR", Map.of("X", "Y\n}"))))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
