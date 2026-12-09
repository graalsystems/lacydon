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

import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.system.*;
import graal.systems.system.port.LoggingManagerInputPort;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpHead;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpPut;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;

import java.io.IOException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Les alertes par webhook d'un job ou d'un workflow.
 *
 * <p><b>Depuis le 2026-10-19</b> (chantier P2 « alertes produit ») :
 * <ul>
 *   <li><b>signées</b> : {@code X-Graal-Signature: t=<epoch>,v1=<hex>} ({@link WebhookSignature}) avec le
 *   secret de la notification ({@link NotificationSecrets}) ; une notification d'avant cette date, sans
 *   {@code id}, part sans signature jusqu'à sa prochaine écriture ;</li>
 *   <li><b>reprises</b> : {@code graal.notifications.webhook.retries} (3) reprises, attente exponentielle à
 *   partir de {@code graal.notifications.webhook.backoff} (1 s), sur une réponse 5xx, un délai dépassé ou une
 *   connexion impossible ; <b>jamais</b> sur une réponse 4xx (le destinataire a refusé : rejouer ne
 *   changerait rien), ni sur une destination refusée (réseau interne, URL illisible) ;</li>
 *   <li><b>détachées</b> : l'envoi et ses reprises ne retiennent plus le traitement de l'événement de run ;</li>
 *   <li><b>tracées</b> : une ligne d'historique par alerte ({@link NotificationDeliveryHistory}) et la métrique
 *   {@code graal.notifications.deliveries} ;</li>
 *   <li>la fin du journal du run ({@code log_tail}) n'accompagne une alerte d'ÉCHEC de job que si la
 *   notification le demande ({@code include_log_tail}, faux par défaut).</li>
 * </ul>
 */
@Slf4j
@Service
public class WebHookNotificationProcessor implements NotificationProcessor {

    /** Un webhook lent ne tient pas un fil de boundedElastic indéfiniment (avant : aucun délai). */
    static final int TIMEOUT_MS = 10_000;
    static final int LOG_TAIL_LINES = 30;
    static final int LOG_TAIL_CHARS = 4_000;
    static final Duration LOG_TAIL_TIMEOUT = Duration.ofSeconds(5);

    /** {@code graal.notifications.deliveries} ; facultatif : les tests construisent ce processeur à la main. */
    private NotificationDeliveries metrics = new NotificationDeliveries(null);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMeterRegistry(io.micrometer.core.instrument.MeterRegistry meterRegistry) {
        this.metrics = new NotificationDeliveries(meterRegistry);
    }

    @Value("${graal.notifications.webhook.allow-private-networks:false}")
    private boolean allowPrivateNetworks;

    /** La console, pour le lien de l'alerte (vide : pas de lien). */
    @Value("${public.urls.console:}")
    private String console;

    @Value("${graal.notifications.webhook.retries:3}")
    private int retries = 3;

    @Value("${graal.notifications.webhook.backoff:PT1S}")
    private Duration backoff = Duration.ofSeconds(1);

    @Value("${graal.notifications.webhook.timeout:PT10S}")
    private Duration timeout = Duration.ofMillis(TIMEOUT_MS);

    @Value("${keycloak.issuers:}")
    private String issuers;

    /** Faux dans les tests : l'envoi est attendu au lieu d'être détaché. */
    boolean detached = true;

    @Setter
    @Autowired(required = false)
    @Lazy
    private NotificationSecrets secrets;

    @Setter
    @Autowired(required = false)
    @Lazy
    private NotificationDeliveryHistory deliveries;

    @Setter
    @Autowired(required = false)
    @Lazy
    private LoggingManagerInputPort logs;

    @Override
    public void onStart(Notification notification, Tenant tenant, Job job, JobRun jobRun) {
        if (notification instanceof WebHookNotification webHookNotification) {
            dispatch(webHookNotification, tenant, Mono.just(AlertPayload.of(tenant, job, jobRun, "start", this.console)));
        }
    }

    @Override
    public void onSuccess(Notification notification, Tenant tenant, Job job, JobRun jobRun) {
        if (notification instanceof WebHookNotification webHookNotification) {
            dispatch(webHookNotification, tenant, Mono.just(AlertPayload.of(tenant, job, jobRun, "success", this.console)));
        }
    }

    @Override
    public void onFailure(Notification notification, Tenant tenant, Job job, JobRun jobRun) {
        if (notification instanceof WebHookNotification webHookNotification) {
            Map<String, Object> payload = AlertPayload.of(tenant, job, jobRun, "failure", this.console);
            dispatch(webHookNotification, tenant, Boolean.TRUE.equals(webHookNotification.getIncludeLogTail())
                    ? withLogTail(tenant, job, jobRun, payload) : Mono.just(payload));
        }
    }

    @Override
    public void onStart(Notification notification, Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        if (notification instanceof WebHookNotification webHookNotification) {
            dispatch(webHookNotification, tenant, Mono.just(AlertPayload.of(tenant, workflow, workflowRun, "start", this.console)));
        }
    }

    @Override
    public void onSuccess(Notification notification, Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        if (notification instanceof WebHookNotification webHookNotification) {
            dispatch(webHookNotification, tenant, Mono.just(AlertPayload.of(tenant, workflow, workflowRun, "success", this.console)));
        }
    }

    @Override
    public void onFailure(Notification notification, Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        if (notification instanceof WebHookNotification webHookNotification) {
            dispatch(webHookNotification, tenant, Mono.just(AlertPayload.of(tenant, workflow, workflowRun, "failure", this.console)));
        }
    }

    @Override
    public void onAlert(Notification notification, Tenant tenant, java.util.Map<String, Object> payload) {
        if (notification instanceof WebHookNotification webHookNotification) {
            // Alerte de SLA (lot L5) : même livraison signée, reprise et historisée que les autres (#162).
            dispatch(webHookNotification, tenant, Mono.just(payload));
        }
    }

    @Override
    public List<Class> getSupportedNotificationTypes() {
        return Arrays.asList(WebHookNotification.class);
    }

    private void dispatch(WebHookNotification hook, Tenant tenant, Mono<Map<String, Object>> payload) {
        Mono<NotificationDelivery> delivery = payload.flatMap(p -> deliver(hook, tenant, p));
        if (this.detached) {
            delivery.subscribe(d -> { }, e -> log.error("Webhook de notification non envoyé : {}", e.getMessage()));
        } else {
            delivery.block();
        }
    }

    /**
     * La fin du journal du run (au plus {@value #LOG_TAIL_LINES} lignes, {@value #LOG_TAIL_CHARS} caractères),
     * lue sous l'identité système du locataire ; illisible ou trop lente : l'alerte part sans.
     */
    Mono<Map<String, Object>> withLogTail(Tenant tenant, Job job, JobRun run, Map<String, Object> payload) {
        if (this.logs == null) {
            return Mono.just(payload);
        }
        return SystemAuthentications.runAsSystem(Mono.defer(() -> this.logs.getLogs(tenant, job, run, null)), tenant.getId(), this.issuers)
                .timeout(LOG_TAIL_TIMEOUT)
                .map(paged -> {
                    Map<String, Object> out = new LinkedHashMap<>(payload);
                    out.put("log_tail", tail(paged));
                    return out;
                })
                .onErrorResume(e -> {
                    log.warn("Fin du journal du run {} illisible pour l'alerte : {}", run.getId(), e.getMessage());
                    return Mono.empty();
                })
                .defaultIfEmpty(payload);
    }

    static String tail(PagedLogs paged) {
        if (paged == null || paged.getLogs() == null) {
            return "";
        }
        List<LogEntry> entries = paged.getLogs().stream()
                .sorted(Comparator.comparing(LogEntry::getAt, Comparator.nullsFirst(Comparator.naturalOrder())))
                .toList();
        String text = entries.subList(Math.max(0, entries.size() - LOG_TAIL_LINES), entries.size()).stream()
                .map(e -> StringUtils.defaultString(e.getMessage()))
                .collect(Collectors.joining("\n"));
        return text.length() <= LOG_TAIL_CHARS ? text : text.substring(text.length() - LOG_TAIL_CHARS);
    }

    /** Une réponse 5xx : seule réponse reprise. */
    static final class ServerError extends RuntimeException {
        final int status;

        ServerError(int status) {
            super("HTTP " + status, null, false, false);
            this.status = status;
        }
    }

    /** Reprise : 5xx, délai dépassé, connexion impossible. Jamais un 4xx ni une destination refusée. */
    static boolean retryable(Throwable e) {
        return e instanceof ServerError || e instanceof IOException && !(e instanceof UnknownHostException);
    }

    /**
     * L'envoi, avec ses reprises, puis sa ligne d'historique. Visible du paquet pour les tests.
     * POST et PUT portent l'alerte en JSON ({@link AlertPayload}) ; GET et HEAD n'en portent pas.
     * {@code X-Graal-Event} nomme l'événement.
     */
    Mono<NotificationDelivery> deliver(WebHookNotification hook, Tenant tenant, Map<String, Object> payload) {
        long started = System.nanoTime();
        NotificationDelivery delivery = Optional.ofNullable(NotificationDeliveryHistory.of(payload, "webhook", hook.getId()))
                .orElseGet(NotificationDelivery::new);
        String deliveryId = delivery.getId() == null ? UUID.randomUUID().toString() : delivery.getId();
        delivery.setDestination(redacted(hook.getUrl()));
        AtomicInteger attempts = new AtomicInteger();
        Mono<Optional<String>> secret = (this.secrets == null || tenant == null ? Mono.<String>empty() : this.secrets.open(tenant, hook.getId()))
                .map(Optional::of)
                .onErrorResume(e -> {
                    // Un secret qu'on ne sait plus ouvrir (clé du coffre tournée) : l'alerte part, non signée, et on le dit.
                    log.error("Secret du webhook {} illisible : alerte envoyée sans signature ({})", hook.getId(), e.getMessage());
                    return Mono.empty();
                })
                .defaultIfEmpty(Optional.empty());
        return secret
                .flatMap(s -> Mono.fromCallable(() -> {
                            attempts.incrementAndGet();
                            return attempt(hook, payload, s.orElse(null), deliveryId);
                        })
                        .subscribeOn(Schedulers.boundedElastic())
                        .retryWhen(Retry.backoff(Math.max(0, this.retries), this.backoff).jitter(0.2)
                                .filter(WebHookNotificationProcessor::retryable)))
                .map(status -> {
                    delivery.setStatusCode(status);
                    delivery.setOutcome(status >= 200 && status < 300 ? NotificationDelivery.DELIVERED : NotificationDelivery.FAILED);
                    return delivery;
                })
                .onErrorResume(error -> {
                    Throwable e = Exceptions.isRetryExhausted(error) && error.getCause() != null ? error.getCause() : error;
                    if (e instanceof ServerError serverError) {
                        delivery.setStatusCode(serverError.status);
                        delivery.setOutcome(NotificationDelivery.FAILED);
                    } else if (e instanceof IllegalArgumentException || e instanceof UnknownHostException && String.valueOf(e.getMessage()).startsWith("webhook refusé")) {
                        delivery.setOutcome(NotificationDelivery.BLOCKED);
                        delivery.setError(e.getMessage());
                    } else {
                        delivery.setOutcome(NotificationDelivery.FAILED);
                        delivery.setError(e.getClass().getSimpleName() + (e.getMessage() == null ? "" : " : " + e.getMessage()));
                    }
                    return Mono.just(delivery);
                })
                .flatMap(d -> {
                    d.setAttempts(Math.max(1, attempts.get()));
                    d.setDurationMs(Duration.ofNanos(System.nanoTime() - started).toMillis());
                    // Jamais les en-têtes (un jeton du destinataire), jamais la requête de l'URL.
                    if (NotificationDelivery.DELIVERED.equals(d.getOutcome())) {
                        log.info("Webhook de notification {} vers {} : HTTP {} ({} essai(s))", payload.get("event"), d.getDestination(), d.getStatusCode(), d.getAttempts());
                    } else {
                        log.error("Webhook de notification {} non délivré vers {} : {} {} ({} essai(s))", payload.get("event"), d.getDestination(),
                                d.getOutcome(), d.getStatusCode() != null ? "HTTP " + d.getStatusCode() : StringUtils.defaultString(d.getError()), d.getAttempts());
                    }
                    // L'issue se compte toujours (graal.notifications.deliveries) ; la destination refusée compte failed.
                    this.metrics.record("webhook", NotificationDeliveries.event(payload),
                            NotificationDelivery.DELIVERED.equals(d.getOutcome()) ? NotificationDeliveries.SENT : NotificationDeliveries.FAILED);
                    if (this.deliveries == null || d.getSourceKind() == null) {
                        return Mono.just(d);
                    }
                    return this.deliveries.record(tenant == null ? null : tenant.getId(), d).thenReturn(d);
                });
    }

    /** Un essai : le code HTTP (2xx, 3xx, 4xx), ou {@link ServerError} sur un 5xx ; une erreur réseau remonte. */
    int attempt(WebHookNotification webHookNotification, Map<String, Object> payload, String secret, String deliveryId) throws IOException {
        Timeout t = Timeout.ofMilliseconds(this.timeout.toMillis());
        // HttpClient 5 : le résolveur et les délais de connexion/socket vivent sur le gestionnaire de
        // connexions, le délai d'attente d'une connexion et de la réponse sur la requête.
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(WebhookDestinations.resolver(this.allowPrivateNetworks))
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(t).setSocketTimeout(t).build())
                .build();
        RequestConfig timeouts = RequestConfig.custom().setConnectionRequestTimeout(t).setResponseTimeout(t).build();
        URI url = WebhookDestinations.check(webHookNotification.getUrl());
        String method = webHookNotification.getMethod() == null ? "post" : webHookNotification.getMethod().toLowerCase(Locale.ROOT);
        HttpUriRequestBase request = switch (method) {
            case "get" -> new HttpGet(url);
            case "post" -> new HttpPost(url);
            case "put" -> new HttpPut(url);
            case "head" -> new HttpHead(url);
            default -> throw new IllegalArgumentException("méthode de webhook refusée : " + method);
        };
        if (webHookNotification.getHeaders() != null) {
            webHookNotification.getHeaders().forEach(request::setHeader);
        }
        byte[] body = new byte[0];
        if (request instanceof HttpPost || request instanceof HttpPut) {
            body = AlertPayload.json(payload).getBytes(StandardCharsets.UTF_8);
            request.setEntity(new ByteArrayEntity(body, ContentType.APPLICATION_JSON));
        }
        // Posés APRÈS les en-têtes du destinataire : ils ne se remplacent pas par la configuration.
        request.setHeader("X-Graal-Event", String.valueOf(payload.get("event")));
        request.setHeader(WebhookSignature.DELIVERY_HEADER, deliveryId);
        if (StringUtils.isNotEmpty(secret)) {
            request.setHeader(WebhookSignature.HEADER, WebhookSignature.header(secret, Instant.now().getEpochSecond(), body));
        } else {
            request.removeHeaders(WebhookSignature.HEADER);
        }
        try (CloseableHttpClient closeableHttpClient = HttpClients.custom()
                .setConnectionManager(connections)
                .disableRedirectHandling()
                .setDefaultRequestConfig(timeouts)
                .build()) {
            int status = closeableHttpClient.execute(request, response -> {
                EntityUtils.consume(response.getEntity());
                return response.getCode();
            });
            if (status >= 500) {
                throw new ServerError(status);
            }
            return status;
        }
    }

    static String redacted(Object url) {
        if (url == null) {
            return "(sans URL)";
        }
        try {
            URI uri = URI.create(url.toString());
            return uri.getScheme() + "://" + uri.getHost() + (uri.getPort() > 0 ? ":" + uri.getPort() : "") + (uri.getRawPath() == null ? "" : uri.getRawPath());
        } catch (IllegalArgumentException e) {
            return "(URL illisible)";
        }
    }
}
