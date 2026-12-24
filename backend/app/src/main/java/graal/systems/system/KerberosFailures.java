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
 * The NAMED reasons for a Kerberos ticket refused to a run (ADR 0114, lot K1): the codes that
 * {@code kerberos-ticket.sh} writes into the termination message of its containers, and what they tell the
 * user (English,
 * like the other run events). Shared by the scheduler ({@code KerberosRunFailures}, {@code failed} event
 * of the run) and by the test of a kerberized connection ({@link ConnectionTestRuns}, lot K4).
 */
public final class KerberosFailures {

    /** The code → its explanation; a code outside this table is never carried over. */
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
        // ADR 0114, lot K2 (PR 3): a `password` identity, whose password could not be written for kinit.
        codes.put("KERBEROS_PASSWORD_INVALID", "the password of the Kerberos identity is unreadable (the value of its secret is the base64 of the password)");
        // ADR 0114, lot K3: a `cluster-secret` identity — the Secret of the infrastructure's namespace, which graal
        // never
        // reads, mounted by the kubelet: absent, or without the declared key.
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

    /** True for a code of the table. */
    public static boolean known(Object code) {
        return code instanceof String s && CODES.containsKey(s);
    }
}
