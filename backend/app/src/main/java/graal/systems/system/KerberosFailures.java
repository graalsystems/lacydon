package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Les raisons NOMMÉES d'un ticket Kerberos refusé à un run (ADR 0114, lot K1) : les codes qu'écrit
 * {@code kerberos-ticket.sh} dans le message de fin de ses conteneurs, et ce qu'ils disent à l'utilisateur (anglais,
 * comme les autres événements de run). Partagées par l'ordonnanceur ({@code KerberosRunFailures}, événement
 * {@code failed} du run) et par le test d'une connexion kerbérisée ({@link ConnectionTestRuns}, lot K4).
 */
public final class KerberosFailures {

    /** Le code → son explication ; un code hors de cette table n'est jamais repris. */
    public static final Map<String, String> CODES;

    static {
        Map<String, String> codes = new LinkedHashMap<>();
        codes.put("KERBEROS_KDC_UNREACHABLE", "no KDC of the realm answered over TCP (KDC down, network policy, or wrong kerberos_kdcs)");
        codes.put("KERBEROS_PRINCIPAL_UNKNOWN", "the KDC does not know this principal");
        codes.put("KERBEROS_KEY_MISMATCH", "the key of the keytab is not the KDC's (wrong password or kvno: was the key rotated?)");
        codes.put("KERBEROS_CLOCK_SKEW", "the clocks of the run and of the KDC differ by more than the allowed skew (5 minutes)");
        codes.put("KERBEROS_ENCTYPE_REFUSED", "no common encryption type: graal only allows AES (aes256-cts-hmac-sha1-96, "
                + "aes128-cts-hmac-sha1-96), RC4 and DES are refused");
        codes.put("KERBEROS_KEYTAB_NO_KEY", "the keytab holds no AES key for this principal (principal name or case, or an RC4-only keytab)");
        codes.put("KERBEROS_KEYTAB_INVALID", "the keytab is unreadable");
        // ADR 0114, lot K2 (PR 3) : une identité `password`, dont le mot de passe n'a pas pu être écrit pour kinit.
        codes.put("KERBEROS_PASSWORD_INVALID", "the password of the Kerberos identity is unreadable (the value of its secret is the base64 of the password)");
        // ADR 0114, lot K3 : une identité `cluster-secret` — le Secret du namespace de l'infrastructure, que graal ne lit
        // jamais, monté par le kubelet : absent, ou sans la clé déclarée.
        codes.put("KERBEROS_KEYTAB_SECRET_NOT_FOUND", "the Secret of the Kerberos identity (cluster-secret) is absent from the namespace "
                + "of the infrastructure, or has no such key (secret_name, secret_key)");
        codes.put("KERBEROS_DELEGATION_TOKEN_NOT_FOUND", "the Secret of the Hadoop delegation tokens (cluster-secret, delegation-token) is "
                + "absent from the namespace of the infrastructure, or has no such key (secret_name, secret_key)");
        codes.put("KERBEROS_DELEGATION_TOKEN_INVALID", "the key of the Secret is not a Hadoop token storage file (hdfs fetchdt -fs hdfs://<namenode> <file>)");
        codes.put("KERBEROS_PRINCIPAL_DISABLED", "the principal is disabled, expired or revoked in the KDC");
        codes.put("KERBEROS_REALM_UNKNOWN", "the realm has no KDC in the krb5.conf of the run");
        codes.put("KERBEROS_KINIT_FAILED", "kinit failed");
        CODES = Collections.unmodifiableMap(codes);
    }

    private KerberosFailures() {
    }

    /** Vrai pour un code de la table. */
    public static boolean known(Object code) {
        return code instanceof String s && CODES.containsKey(s);
    }
}
