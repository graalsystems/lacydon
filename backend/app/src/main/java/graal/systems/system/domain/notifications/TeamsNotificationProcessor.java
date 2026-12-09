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

import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Notification;
import graal.systems.system.NotificationProcessor;
import graal.systems.system.TeamsNotification;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.adapter.SecretRepositoryAdapter;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Le canal Microsoft Teams (lot L5, 2026-10-21) : une carte adaptative postée sur un webhook entrant
 * (connecteur ou « Workflows »).
 *
 * <p><b>L'URL est un secret du locataire.</b> Le job ne porte que l'identifiant du secret
 * ({@link TeamsNotification#getSecret()}) ; l'URL est lue et ouverte (coffre du locataire) au moment de
 * l'envoi. Elle ne va ni dans le contrat, ni dans un journal : le chemin et la requête de l'URL SONT le
 * secret, aussi les journaux ne nomment que l'hôte (jamais le chemin, jamais le message d'une exception
 * qui pourrait citer l'URL). Même garde réseau que les webhooks ({@link WebhookDestinations}) : https,
 * pas de redirection, pas d'adresse interne.</p>
 */
@Slf4j
@Service
public class TeamsNotificationProcessor implements NotificationProcessor {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final SecretRepositoryAdapter secrets;
    private final graal.systems.system.domain.TenantSecretValues secretValues;
    private final boolean allowPrivateNetworks;
    private final String console;

    @Autowired
    public TeamsNotificationProcessor(@Lazy SecretRepositoryAdapter secrets, @Lazy graal.systems.system.domain.TenantSecretValues secretValues,
                                      @Value("${graal.notifications.webhook.allow-private-networks:false}") boolean allowPrivateNetworks,
                                      @Value("${public.urls.console:}") String console) {
        this.secrets = secrets;
        this.secretValues = secretValues;
        this.allowPrivateNetworks = allowPrivateNetworks;
        this.console = console;
    }

    @Override
    public void onStart(Notification notification, Tenant tenant, Job job, JobRun jobRun) {
        if (notification instanceof TeamsNotification teams) {
            send(teams, tenant, AlertPayload.of(tenant, job, jobRun, "start", this.console));
        }
    }

    @Override
    public void onSuccess(Notification notification, Tenant tenant, Job job, JobRun jobRun) {
        if (notification instanceof TeamsNotification teams) {
            send(teams, tenant, AlertPayload.of(tenant, job, jobRun, "success", this.console));
        }
    }

    @Override
    public void onFailure(Notification notification, Tenant tenant, Job job, JobRun jobRun) {
        if (notification instanceof TeamsNotification teams) {
            send(teams, tenant, AlertPayload.of(tenant, job, jobRun, "failure", this.console));
        }
    }

    @Override
    public void onStart(Notification notification, Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        if (notification instanceof TeamsNotification teams) {
            send(teams, tenant, AlertPayload.of(tenant, workflow, workflowRun, "start", this.console));
        }
    }

    @Override
    public void onSuccess(Notification notification, Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        if (notification instanceof TeamsNotification teams) {
            send(teams, tenant, AlertPayload.of(tenant, workflow, workflowRun, "success", this.console));
        }
    }

    @Override
    public void onFailure(Notification notification, Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        if (notification instanceof TeamsNotification teams) {
            send(teams, tenant, AlertPayload.of(tenant, workflow, workflowRun, "failure", this.console));
        }
    }

    @Override
    public void onAlert(Notification notification, Tenant tenant, Map<String, Object> payload) {
        if (notification instanceof TeamsNotification teams) {
            send(teams, tenant, payload);
        }
    }

    @Override
    public List<Class> getSupportedNotificationTypes() {
        return List.of(TeamsNotification.class);
    }

    /** La carte adaptative, visible du paquet pour les tests. Aucun secret : seulement le contenu de l'alerte. */
    static Map<String, Object> card(TeamsNotification teams, Map<String, Object> payload) {
        List<Object> body = new ArrayList<>();
        body.add(Map.of("type", "TextBlock", "weight", "Bolder", "size", "Medium", "wrap", true,
                "text", StringUtils.isBlank(teams.getTitle()) ? AlertPayload.subject(payload) : teams.getTitle()));
        if (payload.get("detail") != null) {
            body.add(Map.of("type", "TextBlock", "wrap", true, "text", String.valueOf(payload.get("detail"))));
        }
        List<Object> facts = new ArrayList<>();
        for (String key : List.of("event", "tenant_id", "project_id", "job_id", "workflow_id", "run_id", "status", "at")) {
            if (payload.get(key) != null) {
                facts.add(Map.of("title", key, "value", String.valueOf(payload.get(key))));
            }
        }
        body.add(Map.of("type", "FactSet", "facts", facts));
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("$schema", "http://adaptivecards.io/schemas/adaptive-card.json");
        content.put("type", "AdaptiveCard");
        content.put("version", "1.4");
        content.put("body", body);
        if (payload.get("url") != null) {
            content.put("actions", List.of(Map.of("type", "Action.OpenUrl", "title", "Ouvrir dans graal", "url", String.valueOf(payload.get("url")))));
        }
        return Map.of("type", "message", "attachments",
                List.of(Map.of("contentType", "application/vnd.microsoft.card.adaptive", "content", content)));
    }

    /** L'URL du webhook : la valeur du secret du locataire, ouverte, décodée du base64 si elle l'est. */
    String resolveUrl(TeamsNotification teams, Tenant tenant) {
        Secret secret = this.secrets.findSecretById(tenant, teams.getSecret()).block(Duration.ofSeconds(10));
        if (secret == null || StringUtils.isBlank(secret.getData())) {
            throw new IllegalStateException("secret Teams introuvable ou vide");
        }
        // ADR 0095 : la valeur peut vivre dans le coffre externe du locataire (borné, échec nommé).
        String value = this.secretValues.open(tenant, secret.getId(), secret.getData()).block(Duration.ofSeconds(30));
        if (StringUtils.isBlank(value)) {
            throw new IllegalStateException("secret Teams vide");
        }
        try {
            String decoded = new String(Base64.getDecoder().decode(value.strip()), StandardCharsets.UTF_8).strip();
            if (decoded.startsWith("http")) {
                return decoded;
            }
        } catch (IllegalArgumentException notBase64) {
            // la valeur est déjà l'URL
        }
        return value.strip();
    }

    void send(TeamsNotification teams, Tenant tenant, Map<String, Object> payload) {
        if (StringUtils.isBlank(teams.getSecret())) {
            log.warn("Alerte {} Teams sans secret : ignorée", payload.get("event"));
            return;
        }
        String host = "(inconnu)";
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
            URI url = WebhookDestinations.check(resolveUrl(teams, tenant));
            host = url.getHost();
            if (!"https".equalsIgnoreCase(url.getScheme()) && !this.allowPrivateNetworks) {
                throw new IllegalArgumentException("webhook Teams : https exigé");
            }
            HttpPost request = new HttpPost(url);
            request.setEntity(new StringEntity(JSON.writeValueAsString(card(teams, payload)), ContentType.APPLICATION_JSON));
            int status = client.execute(request, response -> {
                EntityUtils.consume(response.getEntity());
                return response.getCode();
            });
            log.info("Alerte {} envoyée à Teams ({}) : HTTP {}", payload.get("event"), host, status);
        } catch (Exception e) {
            // Jamais e.getMessage() : une exception de connexion ou d'URL peut citer l'URL, qui est le secret.
            log.error("Alerte {} non envoyée à Teams ({}) : {}", payload.get("event"), host, e.getClass().getSimpleName());
        }
    }

}
