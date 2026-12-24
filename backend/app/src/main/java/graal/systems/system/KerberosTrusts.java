package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.List;
import java.util.regex.Pattern;

/**
 * The pure rules of the cross-realm trusts of a managed KDC (lot KG3, ADR 0114): what a partner realm may be, and the
 * {@code krb5.conf} fragment graal renders for the clients of the partner. No state, nothing logged.
 */
public final class KerberosTrusts {

    /** The rule of the realms of graal (the KDC, the image): upper case, digits, dots, dashes. */
    public static final Pattern REALM = Pattern.compile("^[A-Z0-9][A-Z0-9.-]{0,62}$");
    /**
     * A partner realm (KG3 review, no. 8): DNS labels in upper case (no empty label, no dash at the edge of a label), 63
     * characters at most — the image applies the same rule.
     */
    public static final Pattern PARTNER = Pattern.compile("^(?=.{1,63}$)[A-Z0-9]([A-Z0-9-]*[A-Z0-9])?(\\.[A-Z0-9]([A-Z0-9-]*[A-Z0-9])?)*$");
    /** The suffix of the default realms of the managed KDCs: never a partner (no trust between two tenants, ADR 0114). */
    public static final String MANAGED_SUFFIX = "GRAAL";
    /** The encryption types of a trust key: AES only (the realm's supported_enctypes), never RC4. */
    public static final List<String> ENCTYPES = List.of("aes256-cts-hmac-sha1-96", "aes128-cts-hmac-sha1-96");
    private static final Pattern KDC = Pattern.compile("^[a-z0-9][a-z0-9.-]{0,252}:[0-9]{1,5}$");

    private KerberosTrusts() {
    }

    /** Null when {@code partner} may be trusted by the KDC of {@code realm}, otherwise why not (never echoes the value). */
    public static String partnerProblem(String realm, String partner) {
        if (partner == null || partner.isBlank()) {
            return "partner_realm is required";
        }
        if (!PARTNER.matcher(partner).matches()) {
            return "partner_realm must be DNS labels in UPPER case, 63 characters at most (an Active Directory realm is its DNS domain in upper case)";
        }
        if (partner.equals(realm)) {
            return "partner_realm is the realm of the managed KDC";
        }
        if (partner.equals(MANAGED_SUFFIX) || partner.endsWith("." + MANAGED_SUFFIX)) {
            return "partner_realm is a realm of graal: no trust between two managed KDCs";
        }
        return null;
    }

    /** {@code krbtgt/<realm>@<partner>}: the principal both sides hold. */
    public static String principal(String realm, String partner) {
        return "krbtgt/" + realm + "@" + partner;
    }

    /**
     * The fragment the clients of the PARTNER merge into their {@code krb5.conf}: the managed realm and its KDC — the address
     * INSIDE the cluster, never the KKDCP relay, whose {@code proxyId} would then sit on every workstation of the partner
     * (KG3 review, no. 4) — and the DIRECT path partner → managed realm ({@code [capaths]}: without it MIT walks the hierarchy
     * and asks the partner for {@code krbtgt/<parent>@…}). No {@code [domain_realm]}: graal does not know the hosts of the
     * services, the administrator adds them.
     */
    public static String partnerKrb5Conf(String realm, String partner, String kdcAddress) {
        if (realm == null || !REALM.matcher(realm).matches()) {
            throw new IllegalArgumentException("realm");
        }
        if (partnerProblem(realm, partner) != null) {
            throw new IllegalArgumentException("partner_realm");
        }
        if (kdcAddress == null || !KDC.matcher(kdcAddress).matches()) {
            throw new IllegalArgumentException("kdc");
        }
        String kdc = kdcAddress;
        return "# Rendered by graal: the clients of " + partner + " reach the services of the managed realm " + realm
                + " (cross-realm trust, ADR 0114 KG3).\n"
                + "# MERGE these sections into their krb5.conf (do not append them: Java keeps only the last [realms] section);\n"
                + "# add [domain_realm] entries for the hosts of the services of " + realm + ".\n"
                + "# The trust is ONE-WAY (" + partner + " -> " + realm + "): never reuse its password for a trust the other way.\n"
                + "[realms]\n"
                + "    " + realm + " = {\n"
                + "        kdc = " + kdc + "\n"
                + "    }\n"
                + "\n"
                + "[capaths]\n"
                + "    " + partner + " = {\n"
                + "        " + realm + " = .\n"
                + "    }\n";
    }
}
