package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The {@code krb5.conf} of a run, ALWAYS rendered by the server from this structured model, never from a
 * supplied text (ADR 0114, decision 2, lot K1). What it imposes, for a {@code kerberos_managed} connection as
 * for a vault keytab ({@code kerberos_principal}):
 *
 * <ul>
 *   <li>AES only on the client side: {@code permitted_enctypes}, {@code default_tkt_enctypes} and
 *       {@code default_tgs_enctypes} =
 *       {@value #AES} — RC4 and DES are neither requested nor accepted (since 2026-04-14, AD only issues AES
 *       by default, CVE-2026-20833);</li>
 *   <li>TCP only ({@code udp_preference_limit = 1}: MIT 1.21.3 refuses the {@code tcp/} prefix of a {@code
 *   kdc}, and
 *       the run's egress only opens TCP), neither DNS ({@code dns_lookup_kdc}, {@code dns_lookup_realm}) nor
 *       reverse resolution ({@code rdns});</li>
 *   <li>no clock skew compensation ({@code kdc_timesync = 0}, K0 bench of 2026-11-26): otherwise MIT 1.21.3
 *   resets its
 *       clock to the time of a {@code KRB_AP_ERR_SKEW} error (unauthenticated) from the KDC, its {@code
 *       kinit} succeeds, and it is the run's Java client (Hadoop, Spark, Flink, Kafka), which does not read
 *       this offset, that then fails without a named reason (JDK 11 against Samba AD 4.20.6 skewed by 2 h:
 *       "Empty nameStrings not allowed" when requesting a service ticket). Without compensation, the
 *       platform's {@code kinit} fails itself: {@code KERBEROS_CLOCK_SKEW};</li>
 *   <li>{@code [domain_realm]}: the DECLARED hosts of Kerberized connections whose service principal is in a
 *       rendered realm, then (lot K2) the hosts and suffixes ({@code .acme.fr}, pattern {@link #SUFFIX})
 *       declared by these realms — otherwise Java clients only take {@code default_realm} (KG3 bench: "Server
 *       not found in Kerberos database" without it);</li>
 *   <li>{@code [capaths]}: those of the identity's realm (lot K2: a run under an AD keytab towards a service
 *   of the
 *       managed realm, through the KG3 trust);</li>
 *   <li>{@code [realms]}: the identity's realm and (lot K2) those of the cited service principals, resolved by
 *       (tenant, name); the encryption types and {@code renew_lifetime} are those of the identity's realm;</li>
 *   <li>a single {@code [realms]} section, where each realm appears only once (the JDK keeps only ONE
 *       {@code [realms]} section when it is repeated: they must be merged, never appended).</li>
 * </ul>
 *
 * <p>Every value is checked here, even coming from an already validated connection: a line break or a brace
 * in a realm, a host or a KDC would add a directive to the file.</p>
 *
 * @param defaultRealm   the realm of the run's identity
 * @param realms         each realm and its KDCs ({@code host[:port]}), in order
 * @param domainRealm    exact host → realm (lowercase), in order
 * @param capaths        client realm → (service realm → intermediate realm or {@code .})
 * @param ticketLifetime the requested ticket lifetime ({@code ticket_lifetime}); {@code null}: the KDC's
 * @param enctypes       the client's encryption types (those of the identity's realm, lot K2); empty: {@value
 * #AES}.
 *                       AES only ({@link #ALLOWED_ENCTYPES}), never RC4 or DES
 * @param renewLifetime  {@code renew_lifetime} (that of the identity's realm, lot K2); {@code null}: absent
 */
public record Krb5Conf(String defaultRealm, Map<String, List<String>> realms, Map<String, String> domainRealm,
                       Map<String, Map<String, String>> capaths, Duration ticketLifetime, List<String> enctypes,
                       Duration renewLifetime) {

    /** The only two client encryption types (in this order of preference). */
    public static final String AES = "aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96";

    /** The only encryption types a run's {@code krb5.conf} may request (those of a declared realm, ADR 0114). */
    public static final List<String> ALLOWED_ENCTYPES = List.of("aes256-cts-hmac-sha1-96", "aes128-cts-hmac-sha1-96",
            "aes256-cts-hmac-sha384-192", "aes128-cts-hmac-sha256-128");

    /** A DNS suffix of {@code [domain_realm]} ({@code .acme.fr}), in lowercase (lot K2: a declared realm carries some). */
    static final Pattern SUFFIX = Pattern.compile("^\\.[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?$");

    /** A realm: the rule of the principals of {@code DataConnections} (letters, digits, dots, hyphens). */
    static final Pattern REALM = Pattern.compile("^[A-Za-z0-9](?:[A-Za-z0-9._-]{0,252}[A-Za-z0-9])?$");
    /** A {@code [domain_realm]} host: a DNS name or an IPv4 address, in lowercase. */
    static final Pattern HOST = Pattern.compile("^[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?$");
    /** A KDC: {@code host[:port]}, or {@code [IPv6][:port]}. */
    static final Pattern KDC = Pattern.compile("^(?:[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?|\\[[0-9A-Fa-f:.]{2,45}])(?::[1-9][0-9]{0,4})?$");

    public Krb5Conf {
        check(REALM, defaultRealm, "realm");
        realms = copy(realms);
        domainRealm = domainRealm == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(domainRealm));
        capaths = capaths == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(capaths));
        if (!realms.containsKey(defaultRealm)) {
            throw new IllegalArgumentException("krb5.conf: the default realm has no KDC");
        }
        realms.forEach((realm, kdcs) -> {
            check(REALM, realm, "realm");
            if (kdcs.isEmpty()) {
                throw new IllegalArgumentException("krb5.conf: realm without a KDC");
            }
            kdcs.forEach(k -> check(KDC, k, "kdc"));
        });
        domainRealm.forEach((host, realm) -> {
            check(host.startsWith(".") ? SUFFIX : HOST, host, "host");
            check(REALM, realm, "realm");
        });
        enctypes = enctypes == null || enctypes.isEmpty() ? null : List.copyOf(enctypes);
        if (enctypes != null && !ALLOWED_ENCTYPES.containsAll(enctypes)) {
            throw new IllegalArgumentException("krb5.conf: encryption type refused (AES only)");
        }
        if (renewLifetime != null && (renewLifetime.isNegative() || renewLifetime.toSeconds() < 60)) {
            throw new IllegalArgumentException("krb5.conf: renew_lifetime of at least 60 s");
        }
        capaths.forEach((client, paths) -> {
            check(REALM, client, "realm");
            paths.forEach((server, via) -> {
                check(REALM, server, "realm");
                if (!".".equals(via)) {
                    check(REALM, via, "realm");
                }
            });
        });
        if (ticketLifetime != null && (ticketLifetime.isNegative() || ticketLifetime.toSeconds() < 60)) {
            throw new IllegalArgumentException("krb5.conf: ticket_lifetime of at least 60 s");
        }
    }

    /** Without encryption types or {@code renew_lifetime} (AES by default): the lot K1 form. */
    public Krb5Conf(String defaultRealm, Map<String, List<String>> realms, Map<String, String> domainRealm,
                    Map<String, Map<String, String>> capaths, Duration ticketLifetime) {
        this(defaultRealm, realms, domainRealm, capaths, ticketLifetime, null, null);
    }

    /** A single realm, its KDCs, nothing else. */
    public static Krb5Conf of(String realm, List<String> kdcs) {
        return new Krb5Conf(realm, Map.of(realm, kdcs), null, null, null);
    }

    public Krb5Conf withDomainRealm(Map<String, String> mapping) {
        return new Krb5Conf(this.defaultRealm, this.realms, mapping, this.capaths, this.ticketLifetime, this.enctypes, this.renewLifetime);
    }

    public Krb5Conf withTicketLifetime(Duration lifetime) {
        return new Krb5Conf(this.defaultRealm, this.realms, this.domainRealm, this.capaths, lifetime, this.enctypes, this.renewLifetime);
    }

    /** Lot K2: the other rendered realms (those of the service principals), after the identity's; a realm already there stays. */
    public Krb5Conf withRealms(Map<String, List<String>> more) {
        Map<String, List<String>> all = new LinkedHashMap<>(this.realms);
        (more == null ? Map.<String, List<String>>of() : more).forEach(all::putIfAbsent);
        return new Krb5Conf(this.defaultRealm, all, this.domainRealm, this.capaths, this.ticketLifetime, this.enctypes, this.renewLifetime);
    }

    /** Lot K2: {@code [capaths]} of the identity's realm. */
    public Krb5Conf withCapaths(Map<String, Map<String, String>> paths) {
        return new Krb5Conf(this.defaultRealm, this.realms, this.domainRealm, paths, this.ticketLifetime, this.enctypes, this.renewLifetime);
    }

    /** Lot K2: the encryption types and {@code renew_lifetime} of the identity's realm. */
    public Krb5Conf withEnctypes(List<String> types, Duration renew) {
        return new Krb5Conf(this.defaultRealm, this.realms, this.domainRealm, this.capaths, this.ticketLifetime, types, renew);
    }

    /** The rendered encryption types, in order of preference. */
    public String enctypeList() {
        return this.enctypes == null ? AES : String.join(" ", this.enctypes);
    }

    /** The file. Sections in MIT order; {@code [domain_realm]} and {@code [capaths]} absent if empty. */
    public String render() {
        StringBuilder conf = new StringBuilder()
                .append("[libdefaults]\n")
                .append("  default_realm = ").append(this.defaultRealm).append('\n')
                .append("  udp_preference_limit = 1\n")
                .append("  dns_lookup_kdc = false\n")
                .append("  dns_lookup_realm = false\n")
                .append("  rdns = false\n")
                .append("  forwardable = false\n")
                .append("  kdc_timesync = 0\n")
                .append("  permitted_enctypes = ").append(enctypeList()).append('\n')
                .append("  default_tkt_enctypes = ").append(enctypeList()).append('\n')
                .append("  default_tgs_enctypes = ").append(enctypeList()).append('\n');
        if (this.ticketLifetime != null) {
            conf.append("  ticket_lifetime = ").append(this.ticketLifetime.toSeconds()).append("s\n");
        }
        if (this.renewLifetime != null) {
            conf.append("  renew_lifetime = ").append(this.renewLifetime.toSeconds()).append("s\n");
        }
        conf.append("[realms]\n");
        this.realms.forEach((realm, kdcs) -> {
            conf.append("  ").append(realm).append(" = {\n");
            kdcs.forEach(kdc -> conf.append("    kdc = ").append(kdc).append('\n'));
            conf.append("  }\n");
        });
        if (!this.domainRealm.isEmpty()) {
            conf.append("[domain_realm]\n");
            this.domainRealm.forEach((host, realm) -> conf.append("  ").append(host).append(" = ").append(realm).append('\n'));
        }
        if (!this.capaths.isEmpty()) {
            conf.append("[capaths]\n");
            this.capaths.forEach((client, paths) -> {
                conf.append("  ").append(client).append(" = {\n");
                paths.forEach((server, via) -> conf.append("    ").append(server).append(" = ").append(via).append('\n'));
                conf.append("  }\n");
            });
        }
        return conf.toString();
    }

    private static Map<String, List<String>> copy(Map<String, List<String>> realms) {
        if (realms == null || realms.isEmpty()) {
            throw new IllegalArgumentException("krb5.conf: no realm");
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        realms.forEach((realm, kdcs) -> out.put(realm, kdcs == null ? List.of() : List.copyOf(kdcs)));
        return java.util.Collections.unmodifiableMap(out);
    }

    private static void check(Pattern rule, String value, String what) {
        if (value == null || !rule.matcher(value).matches()) {
            throw new IllegalArgumentException("krb5.conf: " + what + " refused");
        }
    }
}
