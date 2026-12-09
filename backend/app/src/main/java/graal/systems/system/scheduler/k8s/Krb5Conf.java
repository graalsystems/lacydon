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
 * Le {@code krb5.conf} d'un run, TOUJOURS rendu par le serveur à partir de ce modèle structuré, jamais d'un texte fourni
 * (ADR 0114, décision 2, lot K1). Ce qu'il impose, pour une connexion {@code kerberos_managed} comme pour une keytab du
 * coffre ({@code kerberos_principal}) :
 *
 * <ul>
 *   <li>AES seul côté client : {@code permitted_enctypes}, {@code default_tkt_enctypes} et {@code default_tgs_enctypes} =
 *       {@value #AES} — RC4 et DES ne sont ni demandés ni acceptés (depuis le 2026-04-14, AD ne délivre plus que de l'AES
 *       par défaut, CVE-2026-20833) ;</li>
 *   <li>TCP seul ({@code udp_preference_limit = 1} : MIT 1.21.3 refuse le préfixe {@code tcp/} d'un {@code kdc}, et
 *       l'egress du run n'ouvre que TCP), ni DNS ({@code dns_lookup_kdc}, {@code dns_lookup_realm}) ni résolution inverse
 *       ({@code rdns}) ;</li>
 *   <li>aucune compensation d'horloge ({@code kdc_timesync = 0}, banc K0 du 2026-11-26) : MIT 1.21.3 recale sinon son
 *       horloge sur l'heure d'une erreur {@code KRB_AP_ERR_SKEW} (non authentifiée) du KDC, son {@code kinit} réussit, et
 *       c'est le client Java du run (Hadoop, Spark, Flink, Kafka), qui ne lit pas ce décalage, qui échoue ensuite sans raison
 *       nommée (JDK 11 contre Samba AD 4.20.6 décalé de 2 h : « Empty nameStrings not allowed » à la demande d'un ticket de
 *       service). Sans compensation, le {@code kinit} de la plateforme échoue lui-même : {@code KERBEROS_CLOCK_SKEW} ;</li>
 *   <li>{@code [domain_realm]} : les hôtes DÉCLARÉS des connexions kerbérisées dont le principal de service est d'un
 *       realm rendu, puis (lot K2) les hôtes et suffixes ({@code .acme.fr}, motif {@link #SUFFIX}) que déclarent ces
 *       realms — les clients Java ne prennent sinon que {@code default_realm} (banc KG3 : « Server not found in Kerberos
 *       database » sans lui) ;</li>
 *   <li>{@code [capaths]} : ceux du realm de l'identité (lot K2 : un run sous une keytab de l'AD vers un service du realm
 *       géré, à travers la confiance KG3) ;</li>
 *   <li>{@code [realms]} : le realm de l'identité et (lot K2) ceux des principaux de service cités, résolus par
 *       (locataire, nom) ; les types de chiffrement et {@code renew_lifetime} sont ceux du realm de l'identité ;</li>
 *   <li>une seule section {@code [realms]}, où chaque realm n'apparaît qu'une fois (le JDK ne garde qu'UNE section
 *       {@code [realms]} quand elle se répète : il faut fusionner, jamais ajouter à la suite).</li>
 * </ul>
 *
 * <p>Chaque valeur est contrôlée ici, même venue d'une connexion déjà validée : un retour à la ligne ou une accolade
 * dans un realm, un hôte ou un KDC ajouterait une directive au fichier.</p>
 *
 * @param defaultRealm   le realm de l'identité du run
 * @param realms         chaque realm et ses KDC ({@code hôte[:port]}), dans l'ordre
 * @param domainRealm    hôte exact → realm (minuscules), dans l'ordre
 * @param capaths        realm du client → (realm du service → realm intermédiaire ou {@code .})
 * @param ticketLifetime la durée demandée du ticket ({@code ticket_lifetime}) ; {@code null} : celle du KDC
 * @param enctypes       les types de chiffrement du client (ceux du realm de l'identité, lot K2) ; vide : {@value #AES}.
 *                       AES seul ({@link #ALLOWED_ENCTYPES}), jamais RC4 ni DES
 * @param renewLifetime  {@code renew_lifetime} (celle du realm de l'identité, lot K2) ; {@code null} : absent
 */
public record Krb5Conf(String defaultRealm, Map<String, List<String>> realms, Map<String, String> domainRealm,
                       Map<String, Map<String, String>> capaths, Duration ticketLifetime, List<String> enctypes,
                       Duration renewLifetime) {

    /** Les deux seuls types de chiffrement du client (dans cet ordre de préférence). */
    public static final String AES = "aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96";

    /** Les seuls types de chiffrement qu'un {@code krb5.conf} de run peut demander (ceux d'un realm déclaré, ADR 0114). */
    public static final List<String> ALLOWED_ENCTYPES = List.of("aes256-cts-hmac-sha1-96", "aes128-cts-hmac-sha1-96",
            "aes256-cts-hmac-sha384-192", "aes128-cts-hmac-sha256-128");

    /** Un suffixe DNS de {@code [domain_realm]} ({@code .acme.fr}), en minuscules (lot K2 : un realm déclaré en porte). */
    static final Pattern SUFFIX = Pattern.compile("^\\.[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?$");

    /** Un realm : la règle des principaux de {@code DataConnections} (lettres, chiffres, points, tirets). */
    static final Pattern REALM = Pattern.compile("^[A-Za-z0-9](?:[A-Za-z0-9._-]{0,252}[A-Za-z0-9])?$");
    /** Un hôte de {@code [domain_realm]} : un nom DNS ou une adresse IPv4, en minuscules. */
    static final Pattern HOST = Pattern.compile("^[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?$");
    /** Un KDC : {@code hôte[:port]}, ou {@code [IPv6][:port]}. */
    static final Pattern KDC = Pattern.compile("^(?:[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?|\\[[0-9A-Fa-f:.]{2,45}])(?::[1-9][0-9]{0,4})?$");

    public Krb5Conf {
        check(REALM, defaultRealm, "realm");
        realms = copy(realms);
        domainRealm = domainRealm == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(domainRealm));
        capaths = capaths == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(capaths));
        if (!realms.containsKey(defaultRealm)) {
            throw new IllegalArgumentException("krb5.conf : le realm par défaut n'a pas de KDC");
        }
        realms.forEach((realm, kdcs) -> {
            check(REALM, realm, "realm");
            if (kdcs.isEmpty()) {
                throw new IllegalArgumentException("krb5.conf : realm sans KDC");
            }
            kdcs.forEach(k -> check(KDC, k, "kdc"));
        });
        domainRealm.forEach((host, realm) -> {
            check(host.startsWith(".") ? SUFFIX : HOST, host, "hôte");
            check(REALM, realm, "realm");
        });
        enctypes = enctypes == null || enctypes.isEmpty() ? null : List.copyOf(enctypes);
        if (enctypes != null && !ALLOWED_ENCTYPES.containsAll(enctypes)) {
            throw new IllegalArgumentException("krb5.conf : type de chiffrement refusé (AES seul)");
        }
        if (renewLifetime != null && (renewLifetime.isNegative() || renewLifetime.toSeconds() < 60)) {
            throw new IllegalArgumentException("krb5.conf : renew_lifetime d'au moins 60 s");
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
            throw new IllegalArgumentException("krb5.conf : ticket_lifetime d'au moins 60 s");
        }
    }

    /** Sans types de chiffrement ni {@code renew_lifetime} (AES par défaut) : la forme du lot K1. */
    public Krb5Conf(String defaultRealm, Map<String, List<String>> realms, Map<String, String> domainRealm,
                    Map<String, Map<String, String>> capaths, Duration ticketLifetime) {
        this(defaultRealm, realms, domainRealm, capaths, ticketLifetime, null, null);
    }

    /** Un seul realm, ses KDC, rien d'autre. */
    public static Krb5Conf of(String realm, List<String> kdcs) {
        return new Krb5Conf(realm, Map.of(realm, kdcs), null, null, null);
    }

    public Krb5Conf withDomainRealm(Map<String, String> mapping) {
        return new Krb5Conf(this.defaultRealm, this.realms, mapping, this.capaths, this.ticketLifetime, this.enctypes, this.renewLifetime);
    }

    public Krb5Conf withTicketLifetime(Duration lifetime) {
        return new Krb5Conf(this.defaultRealm, this.realms, this.domainRealm, this.capaths, lifetime, this.enctypes, this.renewLifetime);
    }

    /** Lot K2 : les autres realms rendus (ceux des principaux de service), après celui de l'identité ; un realm déjà là reste. */
    public Krb5Conf withRealms(Map<String, List<String>> more) {
        Map<String, List<String>> all = new LinkedHashMap<>(this.realms);
        (more == null ? Map.<String, List<String>>of() : more).forEach(all::putIfAbsent);
        return new Krb5Conf(this.defaultRealm, all, this.domainRealm, this.capaths, this.ticketLifetime, this.enctypes, this.renewLifetime);
    }

    /** Lot K2 : {@code [capaths]} du realm de l'identité. */
    public Krb5Conf withCapaths(Map<String, Map<String, String>> paths) {
        return new Krb5Conf(this.defaultRealm, this.realms, this.domainRealm, paths, this.ticketLifetime, this.enctypes, this.renewLifetime);
    }

    /** Lot K2 : les types de chiffrement et {@code renew_lifetime} du realm de l'identité. */
    public Krb5Conf withEnctypes(List<String> types, Duration renew) {
        return new Krb5Conf(this.defaultRealm, this.realms, this.domainRealm, this.capaths, this.ticketLifetime, types, renew);
    }

    /** Les types de chiffrement rendus, dans l'ordre de préférence. */
    public String enctypeList() {
        return this.enctypes == null ? AES : String.join(" ", this.enctypes);
    }

    /** Le fichier. Sections dans l'ordre de MIT ; {@code [domain_realm]} et {@code [capaths]} absents s'ils sont vides. */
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
            throw new IllegalArgumentException("krb5.conf : aucun realm");
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        realms.forEach((realm, kdcs) -> out.put(realm, kdcs == null ? List.of() : List.copyOf(kdcs)));
        return java.util.Collections.unmodifiableMap(out);
    }

    private static void check(Pattern rule, String value, String what) {
        if (value == null || !rule.matcher(value).matches()) {
            throw new IllegalArgumentException("krb5.conf : " + what + " refusé");
        }
    }
}
