package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.net.DestinationPolicy;
import lombok.Data;

import java.util.Locale;
import java.util.regex.Pattern;

@Data
public class OracleOptions extends ExternalDataWarehouseOptions {

    /** The characters of a service name: none of them can open a parameter or a connect descriptor. */
    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9_.-]+$");

    /**
     * Is this {@code ssl_mode} encrypted? Absent or {@code disable}: in clear. Anything else is encrypted, an
     * unknown value included: it is then verified, never sent in clear (ADR 0141).
     */
    public static boolean tls(String sslMode) {
        String mode = sslMode == null ? "" : sslMode.strip().toLowerCase(Locale.ROOT);
        return !mode.isEmpty() && !"disable".equals(mode);
    }

    /**
     * {@code jdbc:oracle:thin:@//host:port/service}, or {@code @tcps://…} when encrypted. The database is the
     * SERVICE NAME.
     */
    public static String jdbcUrl(String authority, String database, String sslMode) {
        return "jdbc:oracle:thin:@" + (tls(sslMode) ? "tcps://" : "//") + authority + "/" + database;
    }

    /**
     * The URL handed to a JOB, which only takes a URL: {@link #jdbcUrl} with the name check written out. The job's
     * own driver checks the certificate on the job's trust store in {@code require} too: it has no setting to
     * skip it, so such a job fails rather than accept a certificate it cannot check.
     */
    public static String jobJdbcUrl(String host, int port, String database, String sslMode) {
        if (host == null || database == null || !NAME.matcher(database).matches()) {
            throw new IllegalArgumentException("host and service name (letters, digits, _ . -) are required");
        }
        String h = host.strip();
        boolean v6 = h.indexOf(':') >= 0;
        String bare = v6 && h.startsWith("[") && h.endsWith("]") ? h.substring(1, h.length() - 1) : h;
        if (!(v6 ? IPV6 : DestinationPolicy.HOSTNAME).matcher(bare).matches()) {
            throw new IllegalArgumentException("host is malformed");
        }
        String url = jdbcUrl((v6 ? "[" + bare + "]" : bare) + ":" + port, database, sslMode);
        return tls(sslMode)
                ? url + "?ssl_server_dn_match=" + !"require".equalsIgnoreCase(sslMode.strip())
                : url;
    }

    private static final Pattern IPV6 = Pattern.compile("^[0-9A-Fa-f:.]+$");
}
