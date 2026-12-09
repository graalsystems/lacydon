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
 * Les réglages {@code graal.edge.*} (ADR 0085), lus une fois par {@link EdgeConfig}. Aucun secret ici :
 * la clé de signature est dans {@link EdgeKeys}, le mot de passe du broker dans la fabrique AMQP.
 *
 * @param enabled         {@code graal.edge.enabled} : faux par défaut ; faux, aucun bean AMQP, le mode agent
 *                        refuse ({@code EDGE_DISABLED}, 501 sur les routes edge)
 * @param apiEndpoint     l'URL de l'API telle que le BOÎTIER la joint ({@code graal.devices.api-endpoint}) :
 *                        commande d'installation, {@code install.sh}, URL MQTT par défaut
 * @param mqttUrl         {@code graal.edge.mqtt.url} ; vide : {@code wss://<hôte de l'API>/mqtt}
 * @param vhost           le vhost RabbitMQ des devices et de graal-api
 * @param runNotAfter     {@code graal.edge.run.not-after} : l'échéance d'une commande run (24 h)
 * @param releaseHold     la retenue d'une commande dont le run n'est pas encore écrit (filet si
 *                        {@code release} n'arrive jamais)
 * @param maxMessageBytes l'enveloppe signée la plus grosse qu'on publie (l'agent en refuse au-delà de 1 Mio)
 * @param maxLogLines     {@code graal.edge.logs.max-lines-per-run} : le plafond des journaux gardés par run
 * @param codeTtl         la durée de vie d'un code d'enrôlement (24 h)
 * @param publishInterval l'intervalle de relève de la boîte d'envoi (le réveil local est immédiat)
 * @param expiryGrace     la marge après {@code not_after} avant de déclarer un run non acquitté {@code RUN_EXPIRED}
 * @param agentImage      l'image de l'agent que {@code install.sh} déploie en pod sur le k3s du site
 *                        ({@code graal.edge.agent-image}, épinglée par digest : {@link #AGENT_IMAGE}) ; vide :
 *                        le script exige {@code --image}
 * @param maxLogBytes     {@code graal.edge.logs.max-bytes-per-run} : le plafond en OCTETS (UTF-8 des lignes) par run
 * @param lateLogs        {@code graal.edge.logs.late-after-terminal} : un lot reçu plus tard après le statut
 *                        terminal du run est refusé
 * @param retention       {@code graal.edge.retention} : journaux envoyés, événements reçus, commandes closes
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

    /** Une image épinglée par digest : {@code <registre>/<chemin>@sha256:<64 hex>}. */
    public static final java.util.regex.Pattern AGENT_IMAGE = java.util.regex.Pattern.compile("^[a-z0-9][A-Za-z0-9.:_/-]*@sha256:[0-9a-f]{64}$");

    /** L'image si elle a la forme {@link #AGENT_IMAGE} ; vide sinon (illisible : jamais rendue au script). */
    public static String validAgentImage(String image) {
        String value = StringUtils.trimToEmpty(image);
        return AGENT_IMAGE.matcher(value).matches() ? value : "";
    }

    public static final long DEFAULT_MAX_LOG_BYTES = 8L * 1024 * 1024;
    public static final Duration DEFAULT_LATE_LOGS = Duration.ofMinutes(10);
    public static final Duration DEFAULT_RETENTION = Duration.ofDays(30);

    /** Les réglages d'avant les plafonds en octets et la rétention : leurs défauts. */
    public EdgeSettings(boolean enabled, String apiEndpoint, String mqttUrl, String vhost, Duration runNotAfter, Duration releaseHold,
                        int maxMessageBytes, int maxLogLines, Duration codeTtl, Duration publishInterval, Duration expiryGrace,
                        String agentImage) {
        this(enabled, apiEndpoint, mqttUrl, vhost, runNotAfter, releaseHold, maxMessageBytes, maxLogLines, codeTtl, publishInterval,
                expiryGrace, agentImage, DEFAULT_MAX_LOG_BYTES, DEFAULT_LATE_LOGS, DEFAULT_RETENTION);
    }

    public static final String EXCHANGE = "amq.topic";
    public static final String EVENTS_QUEUE = "graal.edge.events";
    public static final String EVENTS_BINDING = "graal.v1.*.*.evt.#";

    /** Des réglages de test : actifs, avec les défauts de production. */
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

    /** L'URL de l'API sans barre finale, si elle est configurée. */
    public Optional<String> api() {
        String value = StringUtils.trimToNull(this.apiEndpoint);
        return value == null ? Optional.empty() : Optional.of(StringUtils.removeEnd(value, "/"));
    }

    /** L'URL MQTT rendue au device à l'enrôlement (§1 : WSS 443 sur l'hôte de l'API, chemin /mqtt). */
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

    /** La clé de routage AMQP d'un sujet MQTT (§1 : « / » devient « . »). */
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
