package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers;
import org.bouncycastle.crypto.ec.CustomNamedCurves;

import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.text.Normalizer;
import java.util.Base64;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The pure rules of the users' tickets by SSO (lot KG2b, ADR 0114 addendum): the name of a user principal, the public key a
 * workstation sends, the {@code krb5.conf} graal renders. No state, nothing logged.
 */
public final class KerberosUserSso {

    /** The rule of the addendum, the same as {@link KdcPkinit}'s user principals. */
    public static final Pattern USER_NAME = Pattern.compile("^[a-z][a-z0-9._-]{0,63}$");
    /** The longest {@code public_key} read (a P-256 SPKI is 91 bytes, 178 in PEM). */
    public static final int MAX_PUBLIC_KEY = 4096;
    /** The token a workstation replaces by the absolute path where it writes {@code ca_pem}. */
    public static final String ANCHORS_PLACEHOLDER = "@GRAAL_PKINIT_ANCHORS@";
    /**
     * Never the name of a person (DK1 review, 2026-12-06): the principals of MIT, and the local accounts that the DEFAULT
     * rule of {@code auth_to_local} gives to the SERVICE principals of the Hadoop ecosystem ({@code hdfs/nn@REALM} → user
     * {@code hdfs}; {@code HTTP/…} → {@code HTTP}, compared in lower case), the system accounts of Unix and the first
     * component of graal's run principals ({@code run/<project>}). A person whose name is one of them is named
     * {@code name_invalid}. A service principal declared in the KDC is checked apart (its first component, whatever it is).
     */
    private static final Set<String> RESERVED = Set.of("krbtgt", "kadmin", "kiprop", "changepw", "history",
            // graal
            "run", "graal",
            // Unix
            "root", "admin", "administrator", "daemon", "bin", "sys", "sync", "nobody", "nogroup", "operator", "adm", "wheel",
            "games", "man", "lp", "mail", "news", "uucp", "proxy", "www-data", "backup", "list", "irc", "gnats", "systemd-network",
            "systemd-resolve", "messagebus", "sshd", "postfix", "ntp", "chrony", "polkitd", "dbus",
            // Kerberos / LDAP / web services
            "host", "http", "https", "ldap", "cifs", "nfs", "ftp", "smtp", "imap", "pop", "dns", "ipa", "sssd", "kpasswd",
            // Hadoop and its neighbours
            "hdfs", "yarn", "mapred", "hadoop", "hive", "hcat", "spark", "trino", "presto", "kafka", "zookeeper", "zk", "postgres",
            "postgresql", "mysql", "hbase", "impala", "livy", "oozie", "ranger", "knox", "nn", "dn", "jn", "rm", "nm", "jhs",
            "httpfs", "kms", "hue", "flink", "solr", "sqoop", "atlas", "nifi", "zeppelin", "airflow", "superset", "kudu", "tez",
            "storm", "druid", "phoenix", "accumulo", "ambari", "cloudera-scm", "hdfs-nfs", "keytrustee", "sentry", "kms-http");
    private static final Pattern HOST = Pattern.compile("^[a-z0-9][a-z0-9.-]{0,252}:[0-9]{1,5}$");
    private static final Pattern PROXY_URL = Pattern.compile("^https://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/[A-Za-z0-9._~-]+)*/api/v1/kerberos/kdcproxy/[0-9a-f]{32}$");
    private static final Pattern REALM = Pattern.compile("^[A-Z0-9][A-Z0-9.-]{0,62}$");
    private static final Pattern MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern NOT_ALLOWED = Pattern.compile("[^a-z0-9._-]");

    private KerberosUserSso() {
    }

    /**
     * The principal of a user from its {@code preferred_username}: lower case (ROOT), accents removed (NFD), the
     * single {@code @} of an e-mail address as {@code -} ({@code alice@acme.fr} gives {@code alice-acme.fr}). Any other
     * character outside {@code [a-z0-9._-]} (a space, a second {@code @}, a non-Latin letter) is REFUSED rather than
     * rewritten (security review of 2026-11-09: fewer names giving the same principal). Empty when the result does not
     * match {@link #USER_NAME} (a digit first, more than 64 characters) or is reserved: the caller refuses by name.
     * Two names that still collide ({@code alice@acme.fr}, {@code alice-acme.fr}) are told apart at the creation: the
     * second {@code sub} gets 409.
     */
    public static java.util.Optional<String> normalise(String username) {
        if (username == null) {
            return java.util.Optional.empty();
        }
        String folded = MARKS.matcher(Normalizer.normalize(username.trim(), Normalizer.Form.NFD)).replaceAll("").toLowerCase(Locale.ROOT);
        if (folded.chars().filter(c -> c == '@').count() > 1) {
            return java.util.Optional.empty();
        }
        String name = folded.replace('@', '-');
        if (NOT_ALLOWED.matcher(name).find()) {
            return java.util.Optional.empty();
        }
        if (!USER_NAME.matcher(name).matches() || RESERVED.contains(name)) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(name);
    }

    /**
     * The public key of a workstation: an SPKI in PEM ({@code -----BEGIN PUBLIC KEY-----}) or its DER in base64, EC on
     * P-256 (named curve prime256v1) only, the point on the curve. Anything else: {@link IllegalArgumentException} whose
     * message names the reason, never the value.
     */
    public static PublicKey parsePublicKey(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("public_key is required");
        }
        if (value.length() > MAX_PUBLIC_KEY) {
            throw new IllegalArgumentException("public_key is longer than " + MAX_PUBLIC_KEY + " characters");
        }
        String text = value.trim();
        if (text.startsWith("-----BEGIN PUBLIC KEY-----")) {
            if (!text.endsWith("-----END PUBLIC KEY-----")) {
                throw new IllegalArgumentException("public_key is not a PEM public key");
            }
            text = text.substring("-----BEGIN PUBLIC KEY-----".length(), text.length() - "-----END PUBLIC KEY-----".length());
        } else if (text.startsWith("-----")) {
            throw new IllegalArgumentException("public_key must be a PUBLIC KEY (SubjectPublicKeyInfo), never a private key or a certificate");
        }
        byte[] der;
        try {
            der = Base64.getMimeDecoder().decode(text.replaceAll("\\s+", ""));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("public_key is neither PEM nor base64");
        }
        SubjectPublicKeyInfo info;
        try {
            info = SubjectPublicKeyInfo.getInstance(der);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("public_key is not a SubjectPublicKeyInfo");
        }
        if (info == null || !X9ObjectIdentifiers.id_ecPublicKey.equals(info.getAlgorithm().getAlgorithm())) {
            throw new IllegalArgumentException("public_key must be an EC key on P-256");
        }
        if (!(info.getAlgorithm().getParameters() instanceof ASN1ObjectIdentifier curve) || !X9ObjectIdentifiers.prime256v1.equals(curve)) {
            throw new IllegalArgumentException("public_key must be on the named curve P-256 (prime256v1)");
        }
        try {
            if (!CustomNamedCurves.getByOID(X9ObjectIdentifiers.prime256v1).getCurve()
                    .decodePoint(info.getPublicKeyData().getOctets()).isValid()) {
                throw new IllegalArgumentException("public_key is not a point of P-256");
            }
            return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(info.getEncoded()));
        } catch (IllegalArgumentException e) {
            throw e.getMessage() != null && e.getMessage().startsWith("public_key") ? e : new IllegalArgumentException("public_key is not a point of P-256");
        } catch (Exception e) {
            throw new IllegalArgumentException("public_key is not a point of P-256");
        }
    }

    /**
     * The {@code krb5.conf} of a workstation, rendered by graal from generated values only: AES only, TCP only
     * ({@code udp_preference_limit = 1}: MIT 1.21 does not know the {@code tcp/} prefix of a {@code kdc}, tried on
     * 2026-11-09: "Cannot contact any KDC"), no DNS, no reverse lookup, and the PKINIT
     * anchor at {@value #ANCHORS_PLACEHOLDER}, which the workstation replaces by the file where it writes {@code
     * ca_pem}.
     */
    public static String krb5Conf(String realm, String kdcAddress) {
        return krb5Conf(realm, kdcAddress, null);
    }

    /**
     * Lot KG2c: with {@code proxyUrl} (the HTTPS KDC proxy of graal, MS-KKDCP), the realm's {@code kdc} is
     * {@code kdc = https://<host>/api/v1/kerberos/kdcproxy/<proxyId>} — MIT krb5 ≥ 1.13 then speaks HTTPS to graal-api,
     * which relays to the KDC: what a workstation off the cluster needs ({@code kinit -X}). The TLS certificate of the
     * edge is checked against the system's store; a workstation that trusts a private authority adds
     * {@code http_anchors = FILE:<ca>} to the realm itself. Without it, the KDC inside the cluster (the KG2b rendering).
     */
    public static String krb5Conf(String realm, String kdcAddress, String proxyUrl) {
        if (realm == null || !REALM.matcher(realm).matches()) {
            throw new IllegalArgumentException("realm");
        }
        if (proxyUrl != null) {
            if (!PROXY_URL.matcher(proxyUrl).matches()) {
                throw new IllegalArgumentException("proxy_url");
            }
            kdcAddress = proxyUrl;
        } else if (kdcAddress == null || !HOST.matcher(kdcAddress).matches()) {
            throw new IllegalArgumentException("kdc");
        }
        String aes = "aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96";
        return "# Rendered by graal (managed KDC of the tenant, ADR 0114). Replace " + ANCHORS_PLACEHOLDER + " by the absolute path of ca_pem.\n"
                + "[libdefaults]\n"
                + "    default_realm = " + realm + "\n"
                + "    dns_lookup_kdc = false\n"
                + "    dns_lookup_realm = false\n"
                + "    dns_canonicalize_hostname = false\n"
                + "    rdns = false\n"
                + "    udp_preference_limit = 1\n"
                + "    allow_weak_crypto = false\n"
                + "    default_tkt_enctypes = " + aes + "\n"
                + "    default_tgs_enctypes = " + aes + "\n"
                + "    permitted_enctypes = " + aes + "\n"
                + "\n"
                + "[realms]\n"
                + "    " + realm + " = {\n"
                + "        kdc = " + kdcAddress + "\n"
                + "        pkinit_anchors = FILE:" + ANCHORS_PLACEHOLDER + "\n"
                + "        pkinit_eku_checking = kpKDC\n"
                + "    }\n";
    }
}
