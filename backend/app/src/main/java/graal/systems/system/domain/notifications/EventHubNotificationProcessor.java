package graal.systems.system.domain.notifications;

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

import graal.systems.core.Tenant;
import graal.systems.system.EventHubNotification;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Notification;
import graal.systems.system.NotificationDelivery;
import graal.systems.system.NotificationProcessor;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Les alertes vers un Azure Event Hub (type {@code eventhub}), par son API REST : un {@code POST} sur
 * {@code https://<espace>.servicebus.windows.net/<hub>/messages}, signé par un jeton SAS tiré de la
 * chaîne de connexion. Le corps est {@code data} s'il est donné, sinon l'alerte en JSON
 * ({@link AlertPayload}). Destination gardée comme un webhook (pas de réseau privé, pas de redirection,
 * 10 s). Avant le 2026-10-10, la méthode d'envoi était un {@code // TODO} : rien ne partait.
 */
@Slf4j
@Service
public class EventHubNotificationProcessor implements NotificationProcessor {

    /** {@code graal.notifications.deliveries} ; facultatif : les tests construisent ce processeur à la main. */
    private NotificationDeliveries metrics = new NotificationDeliveries(null);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMeterRegistry(io.micrometer.core.instrument.MeterRegistry meterRegistry) {
        this.metrics = new NotificationDeliveries(meterRegistry);
    }

    @Value("${graal.notifications.webhook.allow-private-networks:false}")
    private boolean allowPrivateNetworks;

    @Value("${public.urls.console:}")
    private String console;

    @Override
    public void onStart(Notification notification, Tenant tenant, Job job, JobRun jobRun) {
        if (notification instanceof EventHubNotification hub) {
            this.metrics.record("eventhub", "start", send(hub, AlertPayload.of(tenant, job, jobRun, "start", this.console)));
        }
    }

    @Override
    public void onSuccess(Notification notification, Tenant tenant, Job job, JobRun jobRun) {
        if (notification instanceof EventHubNotification hub) {
            this.metrics.record("eventhub", "success", send(hub, AlertPayload.of(tenant, job, jobRun, "success", this.console)));
        }
    }

    @Override
    public void onFailure(Notification notification, Tenant tenant, Job job, JobRun jobRun) {
        if (notification instanceof EventHubNotification hub) {
            this.metrics.record("eventhub", "failure", send(hub, AlertPayload.of(tenant, job, jobRun, "failure", this.console)));
        }
    }

    @Override
    public void onStart(Notification notification, Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        if (notification instanceof EventHubNotification hub) {
            this.metrics.record("eventhub", "start", send(hub, AlertPayload.of(tenant, workflow, workflowRun, "start", this.console)));
        }
    }

    @Override
    public void onSuccess(Notification notification, Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        if (notification instanceof EventHubNotification hub) {
            this.metrics.record("eventhub", "success", send(hub, AlertPayload.of(tenant, workflow, workflowRun, "success", this.console)));
        }
    }

    @Override
    public void onFailure(Notification notification, Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        if (notification instanceof EventHubNotification hub) {
            this.metrics.record("eventhub", "failure", send(hub, AlertPayload.of(tenant, workflow, workflowRun, "failure", this.console)));
        }
    }

    @Override
    public void onAlert(Notification notification, Tenant tenant, Map<String, Object> payload) {
        if (notification instanceof EventHubNotification hub) {
            this.metrics.record("eventhub", "alert", send(hub, payload));
        }
    }

    @Override
    public List<Class> getSupportedNotificationTypes() {
        return Arrays.asList(EventHubNotification.class);
    }

    /** La chaîne de connexion, clé par clé ({@code Endpoint=sb://…/;SharedAccessKeyName=…;SharedAccessKey=…;EntityPath=…}). */
    static Map<String, String> parse(String connectionString) {
        Map<String, String> out = new HashMap<>();
        for (String part : StringUtils.defaultString(connectionString).split(";")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                out.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim());
            }
        }
        return out;
    }

    /** L'URL des messages du hub, en https. */
    static URI messages(Map<String, String> parts) {
        String endpoint = parts.get("Endpoint");
        String hub = parts.get("EntityPath");
        if (StringUtils.isAnyBlank(endpoint, hub, parts.get("SharedAccessKeyName"), parts.get("SharedAccessKey"))) {
            throw new IllegalArgumentException("chaîne de connexion Event Hub incomplète (Endpoint, SharedAccessKeyName, SharedAccessKey, EntityPath)");
        }
        URI base = URI.create(endpoint.replaceFirst("^sb://", "https://"));
        return URI.create("https://" + base.getHost() + "/" + URLEncoder.encode(hub, StandardCharsets.UTF_8) + "/messages");
    }

    /** Le jeton SAS d'une ressource (documentation Azure « Generate SAS token »), valable une heure. */
    static String sas(URI resource, String keyName, String key, Instant now) {
        try {
            String uri = URLEncoder.encode(resource.toString(), StandardCharsets.UTF_8);
            long expiry = now.getEpochSecond() + 3600;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String signature = Base64.getEncoder().encodeToString(mac.doFinal((uri + "\n" + expiry).getBytes(StandardCharsets.UTF_8)));
            return "SharedAccessSignature sr=" + uri + "&sig=" + URLEncoder.encode(signature, StandardCharsets.UTF_8)
                    + "&se=" + expiry + "&skn=" + URLEncoder.encode(keyName, StandardCharsets.UTF_8);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    String send(EventHubNotification hub, Map<String, Object> payload) {
        Timeout timeout = Timeout.ofMilliseconds(WebHookNotificationProcessor.TIMEOUT_MS);
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(WebhookDestinations.resolver(this.allowPrivateNetworks))
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(timeout).setSocketTimeout(timeout).build())
                .build();
        try (CloseableHttpClient client = HttpClients.custom()
                .setConnectionManager(connections)
                .disableRedirectHandling()
                .setDefaultRequestConfig(RequestConfig.custom().setConnectionRequestTimeout(timeout).setResponseTimeout(timeout).build())
                .build()) {
            Map<String, String> parts = parse(hub.getConnectionString());
            URI url = WebhookDestinations.check(messages(parts).toString());
            HttpPost request = new HttpPost(url);
            request.setHeader("Authorization", sas(url, parts.get("SharedAccessKeyName"), parts.get("SharedAccessKey"), Instant.now()));
            request.setEntity(new StringEntity(StringUtils.isBlank(hub.getData()) ? AlertPayload.json(payload) : hub.getData(),
                    ContentType.APPLICATION_JSON));
            int status = client.execute(request, response -> {
                EntityUtils.consume(response.getEntity());
                return response.getCode();
            });
            log.info("Alerte {} vers l'Event Hub {} : HTTP {}", payload.get("event"), url.getHost(), status);
            record(payload, status >= 200 && status < 300 ? NotificationDelivery.DELIVERED : NotificationDelivery.FAILED, status, null, url.getHost());
            return NotificationDeliveries.ofHttpStatus(status);
        } catch (Exception e) {
            // Jamais la chaîne de connexion : elle porte la clé.
            log.error("Alerte {} non envoyée vers l'Event Hub : {}", payload.get("event"), e.getMessage());
            boolean blocked = e instanceof IllegalArgumentException
                    || e instanceof java.net.UnknownHostException && String.valueOf(e.getMessage()).startsWith("webhook refusé");
            record(payload, blocked ? NotificationDelivery.BLOCKED : NotificationDelivery.FAILED, null, e.getClass().getSimpleName(), null);
            return NotificationDeliveries.FAILED;
        }
    }

    /** L'historique d'envoi et la métrique (2026-10-19) ; absent dans les tests unitaires. */
    @lombok.Setter
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private NotificationDeliveryHistory deliveries;

    /** Détaché ; jamais la chaîne de connexion ni le corps dans la ligne : l'hôte seul. */
    private void record(Map<String, Object> payload, String outcome, Integer status, String error, String host) {
        NotificationDelivery delivery = NotificationDeliveryHistory.of(payload, "eventhub", null);
        if (this.deliveries == null || delivery == null) {
            return;
        }
        delivery.setOutcome(outcome);
        delivery.setStatusCode(status);
        delivery.setError(error);
        delivery.setDestination(host);
        Object tenantId = payload.get("tenant_id");
        this.deliveries.record(tenantId == null ? null : String.valueOf(tenantId), delivery).subscribe();
    }
}
