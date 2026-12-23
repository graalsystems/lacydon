package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.commons.lang3.StringUtils;

import java.net.URI;
import java.time.Duration;
import java.util.Optional;

/**
 * The {@code graal.edge.*} settings (ADR 0085), read once by {@link EdgeConfig}. No secret here:
 * the signing key is in {@link EdgeKeys}, the broker password in the AMQP factory.
 *
 * @param enabled         {@code graal.edge.enabled}: false by default; false, no AMQP bean, agent mode
 *                        refuses ({@code EDGE_DISABLED}, 501 on the edge routes)
 * @param apiEndpoint     the API URL as the DEVICE BOX reaches it ({@code graal.devices.api-endpoint}):
 *                        installation command, {@code install.sh}, default MQTT URL
 * @param mqttUrl         {@code graal.edge.mqtt.url}; empty: {@code wss://<API host>/mqtt}
 * @param vhost           the RabbitMQ vhost of the devices and of graal-api
 * @param runNotAfter     {@code graal.edge.run.not-after}: the deadline of a run command (24 h)
 * @param releaseHold     the hold of a command whose run is not yet written (safety net if
 *                        {@code release} never arrives)
 * @param maxMessageBytes the largest signed envelope that is published (the agent refuses beyond 1 MiB)
 * @param maxLogLines     {@code graal.edge.logs.max-lines-per-run}: the ceiling of logs kept per run
 * @param codeTtl         the lifetime of an enrollment code (24 h)
 * @param publishInterval the outbox polling interval (the local wake-up is immediate)
 * @param expiryGrace     the margin after {@code not_after} before declaring an unacknowledged run {@code
 * RUN_EXPIRED}
 * @param agentImage      the agent image that {@code install.sh} deploys as a pod on the site's k3s
 *                        ({@code graal.edge.agent-image}, pinned by digest: {@link #AGENT_IMAGE}); empty:
 *                        the script requires {@code --image}
 * @param maxLogBytes     {@code graal.edge.logs.max-bytes-per-run}: the ceiling in BYTES (UTF-8 of the lines)
 * per run
 * @param lateLogs        {@code graal.edge.logs.late-after-terminal}: a batch received later than this after the
 * run's
 *                        terminal status is refused
 * @param retention       {@code graal.edge.retention}: sent logs, received events, closed commands
 */
public record EdgeSettings(boolean enabled,
                           String apiEndpoint,
                           String mqttUrl,
                           String vhost,
                           Duration runNotAfter,
                           Duration releaseHold,
                           int maxMessageBytes,
                           int maxLogLines,
                           Duration codeTtl,
                           Duration publishInterval,
                           Duration expiryGrace,
                           String agentImage,
                           long maxLogBytes,
                           Duration lateLogs,
                           Duration retention) {

    /** An image pinned by digest: {@code <registry>/<path>@sha256:<64 hex>}. */
    public static final java.util.regex.Pattern AGENT_IMAGE = java.util.regex.Pattern.compile("^[a-z0-9][A-Za-z0-9.:_/-]*@sha256:[0-9a-f]{64}$");

    /** The image if it has the shape {@link #AGENT_IMAGE}; empty otherwise (unreadable: never handed to the script). */
    public static String validAgentImage(String image) {
        String value = StringUtils.trimToEmpty(image);
        return AGENT_IMAGE.matcher(value).matches() ? value : "";
    }

    public static final long DEFAULT_MAX_LOG_BYTES = 8L * 1024 * 1024;
    public static final Duration DEFAULT_LATE_LOGS = Duration.ofMinutes(10);
    public static final Duration DEFAULT_RETENTION = Duration.ofDays(30);

    /** The settings from before the byte ceilings and retention: their defaults. */
    public EdgeSettings(boolean enabled, String apiEndpoint, String mqttUrl, String vhost, Duration runNotAfter, Duration releaseHold,
                        int maxMessageBytes, int maxLogLines, Duration codeTtl, Duration publishInterval, Duration expiryGrace,
                        String agentImage) {
        this(enabled, apiEndpoint, mqttUrl, vhost, runNotAfter, releaseHold, maxMessageBytes, maxLogLines, codeTtl, publishInterval,
                expiryGrace, agentImage, DEFAULT_MAX_LOG_BYTES, DEFAULT_LATE_LOGS, DEFAULT_RETENTION);
    }

    public static final String EXCHANGE = "amq.topic";
    public static final String EVENTS_QUEUE = "graal.edge.events";
    public static final String EVENTS_BINDING = "graal.v1.*.*.evt.#";

    /** Test settings: active, with the production defaults. */
    public static EdgeSettings defaults() {
        return new EdgeSettings(true, "https://api.graal.example", "", "/", Duration.ofHours(24), Duration.ofSeconds(30),
                1024 * 1024, 10_000, Duration.ofHours(24), Duration.ofSeconds(2), Duration.ofMinutes(1), "");
    }

    public EdgeSettings withNotAfter(Duration notAfter) {
        return new EdgeSettings(enabled, apiEndpoint, mqttUrl, vhost, notAfter, releaseHold, maxMessageBytes, maxLogLines,
                codeTtl, publishInterval, expiryGrace, agentImage, maxLogBytes, lateLogs, retention);
    }

    public EdgeSettings withMaxLogLines(int lines) {
        return new EdgeSettings(enabled, apiEndpoint, mqttUrl, vhost, runNotAfter, releaseHold, maxMessageBytes, lines,
                codeTtl, publishInterval, expiryGrace, agentImage, maxLogBytes, lateLogs, retention);
    }

    public EdgeSettings withMaxMessageBytes(int bytes) {
        return new EdgeSettings(enabled, apiEndpoint, mqttUrl, vhost, runNotAfter, releaseHold, bytes, maxLogLines,
                codeTtl, publishInterval, expiryGrace, agentImage, maxLogBytes, lateLogs, retention);
    }

    public EdgeSettings withMaxLogBytes(long bytes) {
        return new EdgeSettings(enabled, apiEndpoint, mqttUrl, vhost, runNotAfter, releaseHold, maxMessageBytes, maxLogLines,
                codeTtl, publishInterval, expiryGrace, agentImage, bytes, lateLogs, retention);
    }

    public EdgeSettings withRetention(Duration value) {
        return new EdgeSettings(enabled, apiEndpoint, mqttUrl, vhost, runNotAfter, releaseHold, maxMessageBytes, maxLogLines,
                codeTtl, publishInterval, expiryGrace, agentImage, maxLogBytes, lateLogs, value);
    }

    /** The API URL without a trailing slash, if it is configured. */
    public Optional<String> api() {
        String value = StringUtils.trimToNull(this.apiEndpoint);
        return value == null ? Optional.empty() : Optional.of(StringUtils.removeEnd(value, "/"));
    }

    /** The MQTT URL given to the device at enrollment (§1: WSS 443 on the API host, path /mqtt). */
    public Optional<String> mqtt() {
        if (StringUtils.isNotBlank(this.mqttUrl)) {
            return Optional.of(this.mqttUrl.trim());
        }
        return api().map(api -> {
            try {
                URI uri = URI.create(api);
                String scheme = "http".equalsIgnoreCase(uri.getScheme()) ? "ws" : "wss";
                return scheme + "://" + uri.getRawAuthority() + "/mqtt";
            } catch (IllegalArgumentException e) {
                return null;
            }
        });
    }

    /** The AMQP routing key of an MQTT topic (§1: "/" becomes "."). */
    public static String commandRoutingKey(String tenant, String device) {
        return "graal.v1." + tenant + "." + device + ".cmd";
    }

    public static String eventRoutingKey(String tenant, String device) {
        return "graal.v1." + tenant + "." + device + ".evt";
    }

    public static String commandTopic(String tenant, String device) {
        return "graal/v1/" + tenant + "/" + device + "/cmd";
    }

    public static String eventTopic(String tenant, String device) {
        return "graal/v1/" + tenant + "/" + device + "/evt";
    }
}
