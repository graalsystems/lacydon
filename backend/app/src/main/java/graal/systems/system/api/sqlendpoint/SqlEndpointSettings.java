package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.commons.lang3.StringUtils;

import java.time.Duration;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * {@code graal.lake.sql-endpoint.*} (ADR 0139).
 *
 * @param host                      the host of the endpoint, with its port when it is not 443; its own, never the API's
 * @param maxRunningPerUser         statements a person may have running at once
 * @param maxRunningPerOrganization statements an organization may have running at once
 * @param maxDuration               the engine stops a query after this
 * @param idleTimeout               a query nobody has asked a page of for this long is cancelled
 * @param authenticationCache       how long a password that was accepted is not asked about again; a minute at most
 * @param failedAttemptsPerMinute   refused passwords accepted from one address
 */
public record SqlEndpointSettings(boolean enabled, String host, int maxRunningPerUser, int maxRunningPerOrganization,
                                  Duration maxDuration, Duration idleTimeout, Duration authenticationCache,
                                  int failedAttemptsPerMinute) {

    private static final Pattern HOST = Pattern.compile("[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?(:\\d{1,5})?");

    public SqlEndpointSettings {
        host = StringUtils.trimToEmpty(host).toLowerCase(Locale.ROOT);
        if (enabled) {
            if (!HOST.matcher(host).matches()) {
                throw new IllegalStateException("graal.lake.sql-endpoint.enabled is true: graal.lake.sql-endpoint.host must "
                        + "name the host of the endpoint, not \"" + host + "\"");
            }
            if (maxRunningPerUser < 1 || maxRunningPerOrganization < 1 || failedAttemptsPerMinute < 1
                    || maxDuration.toSeconds() < 1 || idleTimeout.toSeconds() < 1 || authenticationCache.isNegative()
                    || authenticationCache.compareTo(Duration.ofMinutes(1)) > 0) {
                throw new IllegalStateException("graal.lake.sql-endpoint: the limits are positive, and the authentication "
                        + "cache lasts a minute at most");
            }
        }
    }

    /** The name, without the port: what the {@code Host} header of a request is compared with. */
    String hostName() {
        int colon = this.host.indexOf(':');
        return colon < 0 ? this.host : this.host.substring(0, colon);
    }

    String origin() {
        return "https://" + this.host;
    }
}
