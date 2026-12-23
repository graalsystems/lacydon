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
 * The Microsoft Teams channel (lot L5, 2026-10-21): an adaptive card posted to an incoming webhook
 * (connector or "Workflows").
 *
 * <p><b>The URL is a tenant secret.</b> The job only carries the secret's id
 * ({@link TeamsNotification#getSecret()}); the URL is read and opened (tenant vault) at
 * send time. It goes neither into the contract nor into a log: the path and query of the URL ARE the
 * secret, so the logs only name the host (never the path, never the message of an exception
 * that could cite the URL). Same network guard as webhooks ({@link WebhookDestinations}): https,
 * no redirect, no internal address.</p>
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

    /** The adaptive card, package-visible for tests. No secret: only the alert's content. */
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
            content.put("actions", List.of(Map.of("type", "Action.OpenUrl", "title", "Open in graal", "url", String.valueOf(payload.get("url")))));
        }
        return Map.of("type", "message", "attachments",
                List.of(Map.of("contentType", "application/vnd.microsoft.card.adaptive", "content", content)));
    }

    /** The webhook URL: the value of the tenant's secret, opened, base64-decoded if it is encoded. */
    String resolveUrl(TeamsNotification teams, Tenant tenant) {
        Secret secret = this.secrets.findSecretById(tenant, teams.getSecret()).block(Duration.ofSeconds(10));
        if (secret == null || StringUtils.isBlank(secret.getData())) {
            throw new IllegalStateException("Teams secret not found or empty");
        }
        // ADR 0095: the value may live in the tenant's external vault (bounded, explicit failure).
        String value = this.secretValues.open(tenant, secret.getId(), secret.getData()).block(Duration.ofSeconds(30));
        if (StringUtils.isBlank(value)) {
            throw new IllegalStateException("empty Teams secret");
        }
        try {
            String decoded = new String(Base64.getDecoder().decode(value.strip()), StandardCharsets.UTF_8).strip();
            if (decoded.startsWith("http")) {
                return decoded;
            }
        } catch (IllegalArgumentException notBase64) {
            // the value is already the URL
        }
        return value.strip();
    }

    void send(TeamsNotification teams, Tenant tenant, Map<String, Object> payload) {
        if (StringUtils.isBlank(teams.getSecret())) {
            log.warn("Teams alert {} without a secret: ignored", payload.get("event"));
            return;
        }
        String host = "(unknown)";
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
                throw new IllegalArgumentException("Teams webhook: https required");
            }
            HttpPost request = new HttpPost(url);
            request.setEntity(new StringEntity(JSON.writeValueAsString(card(teams, payload)), ContentType.APPLICATION_JSON));
            int status = client.execute(request, response -> {
                EntityUtils.consume(response.getEntity());
                return response.getCode();
            });
            log.info("Alert {} sent to Teams ({}): HTTP {}", payload.get("event"), host, status);
        } catch (Exception e) {
            // Never e.getMessage(): a connection or URL exception may cite the URL, which is the secret.
            log.error("Alert {} not sent to Teams ({}): {}", payload.get("event"), host, e.getClass().getSimpleName());
        }
    }

}
