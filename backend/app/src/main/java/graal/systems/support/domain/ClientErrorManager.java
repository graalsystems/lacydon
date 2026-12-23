package graal.systems.support.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import graal.systems.core.FeatureDisabledException;
import graal.systems.support.ClientError;
import graal.systems.support.StandardErrorCodes;
import graal.systems.support.port.ClientErrorInputPort;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * The console errors, reported to the deployment's API (2026-10-19, P2 workstream "client errors").
 *
 * <h2>What is done with them</h2>
 * <p>One WARN line per report, as {@code key=value} on a single line (the newlines of the
 * stack are escaped: a report cannot forge a false log line), and the Micrometer counter
 * {@code graal.client.errors} ({@code kind} label, four values). <strong>No
 * database write, nothing sent to a third party</strong>: the site's "no telemetry" promise remains
 * true — nothing goes to the vendor, the log stays in the operator's cluster.</p>
 *
 * <h2>Limits</h2>
 * <ul>
 *   <li>rate: {@code graal.client-errors.max-per-minute} (default {@value #DEFAULT_MAX_PER_MINUTE}) per
 *       caller (tenant + token identifier), fixed one-minute window, PER REPLICA (like
 *       {@code PublicPostRateLimit}); beyond that, 429;</li>
 *   <li>fields: {@code message} truncated to {@value #MAX_MESSAGE}, {@code stack} to {@value #MAX_STACK},
 *       {@code userAgent} to {@value #MAX_USER_AGENT} characters; {@code route} is a PATH (cut at the
 *       first {@code ?} or {@code #}, {@value #MAX_ROUTE} at most); query strings and fragments of
 *       URLs quoted by the message or the stack are removed (a token, a search term);</li>
 *   <li>{@code traceId} and {@code release}: a closed format, otherwise 400.</li>
 * </ul>
 *
 * <p>Switch {@code graal.client-errors.enabled} (default true): off, {@link #admit} raises
 * {@link FeatureDisabledException} — 501 {@code feature_disabled}, never 404.</p>
 */
@Slf4j
@Component
public class ClientErrorManager implements ClientErrorInputPort {

    public static final String FEATURE = "client-errors";
    public static final String METRIC = "graal.client.errors";
    public static final String REJECTED_METRIC = "graal.client.errors.rejected";
    public static final int DEFAULT_MAX_PER_MINUTE = 30;
    static final int MAX_MESSAGE = 1000;
    static final int MAX_STACK = 8000;
    static final int MAX_USER_AGENT = 512;
    static final int MAX_ROUTE = 256;

    private static final Pattern TRACE_ID = Pattern.compile("^[A-Za-z0-9._:-]{1,128}$");
    private static final Pattern RELEASE = Pattern.compile("^[A-Za-z0-9._+-]{1,64}$");
    /**
     * A query string or fragment stuck to a word ({@code https://h/a.js?v=1:12:34},
     * {@code /api/v1/search?q=payroll}): removed, keeping the {@code :line:column} of a stack frame.
     */
    private static final Pattern QUERY = Pattern.compile("(?<=[\\w/.\\-~%])[?#][^\\s'\"()<>\\[\\]]+?((?::\\d+){1,2})?(?=[\\s'\"()<>\\[\\]]|$)");
    /** Control characters other than line feed and tab. */
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}&&[^\\n\\t]]");

    private final boolean enabled;
    private final int maxPerMinute;
    private final Cache<String, AtomicInteger> attempts;
    private final MeterRegistry registry;

    public ClientErrorManager(@Value("${graal.client-errors.enabled:true}") boolean enabled,
                              @Value("${graal.client-errors.max-per-minute:" + DEFAULT_MAX_PER_MINUTE + "}") int maxPerMinute,
                              ObjectProvider<MeterRegistry> registry) {
        this.enabled = enabled;
        this.maxPerMinute = maxPerMinute;
        this.attempts = CacheBuilder.newBuilder()
                .expireAfterWrite(1, TimeUnit.MINUTES)
                .maximumSize(100_000)
                .build();
        this.registry = registry.getIfAvailable();
    }

    @Override
    public Mono<Boolean> admit(String tenantId, String principalId) {
        if (!this.enabled) {
            return Mono.error(new FeatureDisabledException(FEATURE));
        }
        String key = tenantId + "/" + principalId;
        AtomicInteger counter;
        try {
            counter = this.attempts.get(key, AtomicInteger::new);
        } catch (ExecutionException e) {
            counter = new AtomicInteger();
        }
        boolean admitted = counter.incrementAndGet() <= this.maxPerMinute;
        if (!admitted) {
            rejected(Rejection.RATE_LIMITED);
            // One line per window, not one per refused report: it is the log that we protect.
            if (counter.get() == this.maxPerMinute + 1) {
                log.warn("client-error rate-limited tenant={} principal={} max-per-minute={}", tenantId, principalId, this.maxPerMinute);
            }
        }
        return Mono.just(admitted);
    }

    @Override
    public Mono<Void> report(String tenantId, String principalId, ClientError error) {
        return Mono.fromRunnable(() -> {
            ClientError clean = sanitize(error);
            ClientError.Kind kind = ClientError.Kind.fromWire(clean.kind()).orElseThrow();
            log.warn("client-error kind={} tenant={} principal={} route=\"{}\" release=\"{}\" traceId={} userAgent=\"{}\" message=\"{}\" stack=\"{}\"",
                    kind.wire(), tenantId, principalId, escape(clean.route()), escape(clean.release()),
                    clean.traceId() == null ? "-" : clean.traceId(), escape(clean.userAgent()),
                    escape(clean.message()), escape(clean.stack()));
            if (this.registry != null) {
                Counter.builder(METRIC).description("Errors reported by the console (POST /client-errors)")
                        .tag("kind", kind.wire()).register(this.registry).increment();
            }
        });
    }

    @Override
    public void rejected(Rejection reason) {
        if (this.registry != null) {
            Counter.builder(REJECTED_METRIC).description("Console error reports refused (POST /client-errors)")
                    .tag("reason", reason.wire()).register(this.registry).increment();
        }
    }

    /**
     * The report as it will be logged, or {@code CLIENT_ERROR_INVALID} (400, and the refusal counted).
     * Visible for tests.
     */
    ClientError sanitize(ClientError error) {
        String kind = error.kind();
        if (kind == null || ClientError.Kind.fromWire(kind).isEmpty()) {
            throw invalid("kind must be one of render, query, mutation, other");
        }
        String message = clip(stripQueries(clean(error.message())), MAX_MESSAGE);
        if (message == null || message.isBlank()) {
            throw invalid("message is mandatory");
        }
        String route = route(error.route());
        String traceId = blankToNull(error.traceId());
        if (traceId != null && !TRACE_ID.matcher(traceId).matches()) {
            throw invalid("traceId is malformed");
        }
        String release = blankToNull(error.release());
        if (release != null && !RELEASE.matcher(release).matches()) {
            throw invalid("release is malformed");
        }
        return new ClientError(kind, message, clip(stripQueries(clean(error.stack())), MAX_STACK), route,
                clip(blankToNull(clean(error.userAgent())), MAX_USER_AGENT), traceId, release);
    }

    private RuntimeException invalid(String why) {
        rejected(Rejection.INVALID);
        return StandardErrorCodes.CLIENT_ERROR_INVALID.wrapAsException(why);
    }

    /** A console path, without query string or fragment; anything other than a path → 400. */
    private String route(String value) {
        String route = blankToNull(clean(value));
        if (route == null) {
            return null;
        }
        int cut = indexOfAny(route, '?', '#');
        if (cut >= 0) {
            route = route.substring(0, cut);
        }
        if (!route.startsWith("/") || route.startsWith("//") || route.chars().anyMatch(Character::isWhitespace)) {
            throw invalid("route must be a path");
        }
        return clip(route, MAX_ROUTE);
    }

    private static int indexOfAny(String value, char... chars) {
        int found = -1;
        for (char c : chars) {
            int i = value.indexOf(c);
            if (i >= 0 && (found < 0 || i < found)) {
                found = i;
            }
        }
        return found;
    }

    static String stripQueries(String value) {
        return value == null ? null : QUERY.matcher(value).replaceAll("$1");
    }

    private static String clean(String value) {
        return value == null ? null : CONTROL.matcher(value).replaceAll(" ");
    }

    private static String clip(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max) + "…";
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    /** A value on ONE log line: backslash, quote and line breaks escaped. */
    static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t");
    }
}
