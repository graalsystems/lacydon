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
 * The webhook alerts of a job or a workflow.
 *
 * <p><b>Since 2026-10-19</b> (P2 workstream "product alerts"):
 * <ul>
 *   <li><b>signed</b>: {@code X-Graal-Signature: t=<epoch>,v1=<hex>} ({@link WebhookSignature}) with the
 *   notification's secret ({@link NotificationSecrets}); a notification from before that date, without
 *   {@code id}, goes unsigned until its next write;</li>
 *   <li><b>retried</b>: {@code graal.notifications.webhook.retries} (3) retries, exponential wait starting from
 *   {@code graal.notifications.webhook.backoff} (1 s), on a 5xx response, an exceeded timeout or an
 *   impossible connection; <b>never</b> on a 4xx response (the recipient refused: replaying would
 *   change nothing), nor on a refused destination (internal network, unreadable URL);</li>
 *   <li><b>detached</b>: the send and its retries no longer hold up the processing of the run event;</li>
 *   <li><b>traced</b>: one history row per alert ({@link NotificationDeliveryHistory}) and the metric
 *   {@code graal.notifications.deliveries};</li>
 *   <li>the end of the run log ({@code log_tail}) only accompanies a job FAILURE alert if the
 *   notification asks for it ({@code include_log_tail}, false by default).</li>
 * </ul>
 */
@Slf4j
@Service
public class WebHookNotificationProcessor implements NotificationProcessor {

    /** A slow webhook does not hold a boundedElastic thread indefinitely (before: no timeout). */
    static final int TIMEOUT_MS = 10_000;
    static final int LOG_TAIL_LINES = 30;
    static final int LOG_TAIL_CHARS = 4_000;
    static final Duration LOG_TAIL_TIMEOUT = Duration.ofSeconds(5);

    /** {@code graal.notifications.deliveries}; optional: the tests build this processor by hand. */
    private NotificationDeliveries metrics = new NotificationDeliveries(null);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMeterRegistry(io.micrometer.core.instrument.MeterRegistry meterRegistry) {
        this.metrics = new NotificationDeliveries(meterRegistry);
    }

    @Value("${graal.notifications.webhook.allow-private-networks:false}")
    private boolean allowPrivateNetworks;

    /** The console, for the alert's link (empty: no link). */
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

    /** False in tests: the send is awaited instead of being detached. */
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
            // SLA alert (lot L5): same signed, retried and recorded delivery as the others (#162).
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
            delivery.subscribe(d -> { }, e -> log.error("Notification webhook not sent: {}", e.getMessage()));
        } else {
            delivery.block();
        }
    }

    /**
     * The end of the run log (at most {@value #LOG_TAIL_LINES} lines, {@value #LOG_TAIL_CHARS} characters),
     * read under the tenant's system identity; unreadable or too slow: the alert goes without it.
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
                    log.warn("End of the log of run {} unreadable for the alert: {}", run.getId(), e.getMessage());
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

    /** A 5xx response: the only response retried. */
    static final class ServerError extends RuntimeException {
        final int status;

        ServerError(int status) {
            super("HTTP " + status, null, false, false);
            this.status = status;
        }
    }

    /** Retry: 5xx, exceeded timeout, impossible connection. Never a 4xx or a refused destination. */
    static boolean retryable(Throwable e) {
        return e instanceof ServerError || e instanceof IOException && !(e instanceof UnknownHostException);
    }

    /**
     * The send, with its retries, then its history row. Package-visible for tests.
     * POST and PUT carry the alert as JSON ({@link AlertPayload}); GET and HEAD carry none.
     * {@code X-Graal-Event} names the event.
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
                    // A secret that can no longer be opened (rotated vault key): the alert goes, unsigned, and we say so.
                    log.error("Unreadable secret of webhook {}: alert sent without a signature ({})", hook.getId(), e.getMessage());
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
                    } else if (e instanceof IllegalArgumentException || e instanceof UnknownHostException && String.valueOf(e.getMessage()).startsWith("webhook refused")) {
                        delivery.setOutcome(NotificationDelivery.BLOCKED);
                        delivery.setError(e.getMessage());
                    } else {
                        delivery.setOutcome(NotificationDelivery.FAILED);
                        delivery.setError(e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
                    }
                    return Mono.just(delivery);
                })
                .flatMap(d -> {
                    d.setAttempts(Math.max(1, attempts.get()));
                    d.setDurationMs(Duration.ofNanos(System.nanoTime() - started).toMillis());
                    // Never the headers (a recipient token), never the URL query.
                    if (NotificationDelivery.DELIVERED.equals(d.getOutcome())) {
                        log.info("Notification webhook {} to {}: HTTP {} ({} attempt(s))", payload.get("event"), d.getDestination(), d.getStatusCode(), d.getAttempts());
                    } else {
                        log.error("Notification webhook {} not delivered to {}: {} {} ({} attempt(s))", payload.get("event"), d.getDestination(),
                                d.getOutcome(), d.getStatusCode() != null ? "HTTP " + d.getStatusCode() : StringUtils.defaultString(d.getError()), d.getAttempts());
                    }
                    // The outcome is always counted (graal.notifications.deliveries); the refused destination counts as failed.
                    this.metrics.record("webhook", NotificationDeliveries.event(payload),
                            NotificationDelivery.DELIVERED.equals(d.getOutcome()) ? NotificationDeliveries.SENT : NotificationDeliveries.FAILED);
                    if (this.deliveries == null || d.getSourceKind() == null) {
                        return Mono.just(d);
                    }
                    return this.deliveries.record(tenant == null ? null : tenant.getId(), d).thenReturn(d);
                });
    }

    /** One attempt: the HTTP code (2xx, 3xx, 4xx), or {@link ServerError} on a 5xx; a network error propagates. */
    int attempt(WebHookNotification webHookNotification, Map<String, Object> payload, String secret, String deliveryId) throws IOException {
        Timeout t = Timeout.ofMilliseconds(this.timeout.toMillis());
        // HttpClient 5: the resolver and the connect/socket timeouts live on the connection
        // manager, the timeout for waiting on a connection and on the response on the request.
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
            default -> throw new IllegalArgumentException("webhook method refused: " + method);
        };
        if (webHookNotification.getHeaders() != null) {
            webHookNotification.getHeaders().forEach(request::setHeader);
        }
        byte[] body = new byte[0];
        if (request instanceof HttpPost || request instanceof HttpPut) {
            body = AlertPayload.json(payload).getBytes(StandardCharsets.UTF_8);
            request.setEntity(new ByteArrayEntity(body, ContentType.APPLICATION_JSON));
        }
        // Set AFTER the recipient's headers: they cannot be replaced by the configuration.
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
            return "(no URL)";
        }
        try {
            URI uri = URI.create(url.toString());
            return uri.getScheme() + "://" + uri.getHost() + (uri.getPort() > 0 ? ":" + uri.getPort() : "") + (uri.getRawPath() == null ? "" : uri.getRawPath());
        } catch (IllegalArgumentException e) {
            return "(unreadable URL)";
        }
    }
}
