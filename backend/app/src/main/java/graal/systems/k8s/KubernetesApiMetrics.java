package graal.systems.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.metrics.GraalMeter;
import io.fabric8.kubernetes.client.http.AsyncBody;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.http.HttpResponse;
import io.fabric8.kubernetes.client.http.Interceptor;
import io.micrometer.core.instrument.MeterRegistry;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * {@code graal.k8s.api.requests{verb, code_class}} : chaque réponse d'un apiserver (requête, ouverture
 * de watch), et chaque échec de connexion ({@code code_class=error}). Posé sur TOUS les clients de
 * {@link DefaultKubernetesClientFactory} (infrastructures et devices) par
 * {@code addOrReplaceInterceptor}.
 *
 * <p>Ni l'hôte, ni le chemin, ni la ressource : ils nommeraient un device, un namespace ou un run.
 * Une rafale de 403 (Role incomplet), de 429 (apiserver qui étrangle) ou d'erreurs de connexion se lit
 * sans eux ; le détail est dans les journaux.</p>
 */
public final class KubernetesApiMetrics implements Interceptor {

    /** Le nom de l'intercepteur dans le client fabric8. */
    public static final String NAME = "graal-metrics";

    static final Set<String> VERBS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");

    private final MeterRegistry registry;

    public KubernetesApiMetrics(MeterRegistry registry) {
        this.registry = registry == null ? GraalMeter.noop() : registry;
    }

    @Override
    public void after(HttpRequest request, HttpResponse<?> response, AsyncBody.Consumer<List<ByteBuffer>> consumer) {
        count(request, codeClass(response == null ? -1 : response.code()));
    }

    @Override
    public void afterConnectionFailure(HttpRequest request, Throwable failure) {
        count(request, "error");
    }

    private void count(HttpRequest request, String codeClass) {
        GraalMeter.K8S_API_REQUESTS.counter(this.registry, verb(request), codeClass).increment();
    }

    /** Le verbe HTTP, borné : une méthode inconnue devient {@code OTHER}. */
    static String verb(HttpRequest request) {
        String method = request == null || request.method() == null ? "" : request.method().toUpperCase(Locale.ROOT);
        return VERBS.contains(method) ? method : "OTHER";
    }

    /** {@code 2xx}, {@code 3xx}, {@code 4xx}, {@code 5xx} ; hors plage : {@code error}. */
    static String codeClass(int code) {
        if (code < 100 || code > 599) {
            return "error";
        }
        return (code / 100) + "xx";
    }
}
