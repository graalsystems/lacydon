package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RequestPredicate;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The operations of the REST contract, read from {@code merged.yaml} as embedded in
 * {@code graal-api.jar} (the {@code protocol} module puts it at the root of the classpath).
 *
 * <p>The contract declares no {@code servers}: all its routes live under
 * {@value #PREFIX}. A few paths carry a query discriminant, inherited from the legacy code that
 * served two operations on the same path depending on a parameter:
 * {@code /tenants/{tenantId}?attribute=realm} (imposed value), {@code /secrets/{secretId}?data}
 * (parameter present), {@code /paymentmethods?favorite|random} (one OR the other).</p>
 */
public final class ContractOperations {

    /** The prefix of all the contract routes. */
    public static final String PREFIX = "/api/v1";

    /** The resource read: that of the {@code protocol} module, never a copy. */
    public static final String RESOURCE = "merged.yaml";

    private static final Set<String> METHODS = Set.of("get", "put", "post", "delete", "patch");

    private ContractOperations() {
    }

    /**
     * A contract operation. {@code query} is the discriminant after {@code ?}, or {@code null};
     * {@code requiredQueryParameters}, the query parameters that the contract declares required
     * (some routers require them in their predicate, like {@code /verifications}).
     */
    public record Operation(HttpMethod method, String path, String query, String operationId,
                            String requestContentType, List<String> requiredQueryParameters,
                            List<MediaType> responseContentTypes, List<MediaType> requestContentTypes) {

        /**
         * True if the body sent ({@code Content-Type}) is one of the types that the contract declares for
         * this operation. Without a {@code Content-Type}, or for an operation without a body, anything is admitted:
         * only a DECLARED and different type is a caller error (415), not a switched-off feature.
         */
        public boolean acceptsBody(java.util.Optional<MediaType> contentType) {
            if (contentType.isEmpty() || this.requestContentTypes.isEmpty()) {
                return true;
            }
            return this.requestContentTypes.stream().anyMatch(t -> t.isCompatibleWith(contentType.get()));
        }

        /**
         * True if the {@code Accept} header admits one of the 2xx response types of the contract. Without an
         * explicit {@code Accept}, or for an operation without a response body, anything is admitted.
         */
        public boolean accepts(List<MediaType> accept) {
            if (accept.isEmpty() || this.responseContentTypes.isEmpty()) {
                return true;
            }
            return accept.stream().anyMatch(a -> this.responseContentTypes.stream().anyMatch(a::isCompatibleWith));
        }

        /** The path as it is served: {@value #PREFIX} + the contract path, without discriminant. */
        public String route() {
            return PREFIX + this.path;
        }

        /** What the contract writes, identically: {@code GET /tenants/{tenantId}?attribute=realm}. */
        public String signature() {
            return this.method.name() + " " + this.path + (this.query == null ? "" : "?" + this.query);
        }

        /**
         * The query discriminant as a predicate: {@code a=b} imposes a value (case
         * ignored, as the security chain does for {@code attribute=realm}), {@code a}
         * requires the presence of the parameter, {@code a|b} one or the other.
         */
        public RequestPredicate queryPredicate() {
            if (this.query == null) {
                return request -> true;
            }
            int equals = this.query.indexOf('=');
            if (equals > 0) {
                String name = this.query.substring(0, equals);
                String value = this.query.substring(equals + 1);
                return request -> request.queryParam(name).filter(value::equalsIgnoreCase).isPresent();
            }
            List<String> names = Arrays.asList(this.query.split("\\|"));
            return request -> names.stream().anyMatch(request.queryParams()::containsKey);
        }
    }

    /** Read once per process: see {@link #load()}. */
    private static volatile List<Operation> loaded;

    /**
     * The operations of {@code merged.yaml}, in file order.
     *
     * <p><strong>Read only once per process</strong> (2026-11-03, startup workstream). Two
     * beans ask for it at startup ({@code AuditRoutes} and {@code ContractFallbackRouting}), and
     * each read parses the 46,000 lines of the contract on the {@code main} thread: 680 ms cold
     * then 390 ms for the second one, measured on 2 CPUs (JDK 25.0.5). The list is immutable
     * ({@code List.copyOf} everywhere, records) and the resource does not change during the life of the
     * process: sharing it changes nothing for the callers.</p>
     */
    public static List<Operation> load() {
        List<Operation> operations = loaded;
        if (operations == null) {
            synchronized (ContractOperations.class) {
                operations = loaded;
                if (operations == null) {
                    operations = read();
                    loaded = operations;
                }
            }
        }
        return operations;
    }

    private static List<Operation> read() {
        try (InputStream in = ContractOperations.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException(RESOURCE + " missing from the classpath: the protocol module is not bundled");
            }
            LoaderOptions options = new LoaderOptions();
            options.setCodePointLimit(16 * 1024 * 1024);
            Map<String, Object> contract = new Yaml(new SafeConstructor(options)).load(in);
            return parse(contract);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @SuppressWarnings("unchecked")
    static List<Operation> parse(Map<String, Object> contract) {
        List<Operation> operations = new ArrayList<>();
        Map<String, Object> paths = (Map<String, Object>) contract.get("paths");
        for (Map.Entry<String, Object> path : paths.entrySet()) {
            String raw = path.getKey();
            int question = raw.indexOf('?');
            String route = question < 0 ? raw : raw.substring(0, question);
            String query = question < 0 ? null : raw.substring(question + 1);
            for (Map.Entry<String, Object> entry : ((Map<String, Object>) path.getValue()).entrySet()) {
                String method = entry.getKey().toLowerCase(Locale.ROOT);
                if (!METHODS.contains(method)) {
                    continue;
                }
                Map<String, Object> operation = (Map<String, Object>) entry.getValue();
                operations.add(new Operation(HttpMethod.valueOf(method.toUpperCase(Locale.ROOT)), route, query,
                        String.valueOf(operation.get("operationId")), requestContentType(operation),
                        requiredQueryParameters(operation), responseContentTypes(operation), requestContentTypes(operation)));
            }
        }
        return List.copyOf(operations);
    }

    private static List<String> requiredQueryParameters(Map<String, Object> operation) {
        List<String> names = new ArrayList<>();
        if (operation.get("parameters") instanceof List<?> parameters) {
            for (Object parameter : parameters) {
                if (parameter instanceof Map<?, ?> p && "query".equals(p.get("in")) && Boolean.TRUE.equals(p.get("required"))) {
                    names.add(String.valueOf(p.get("name")));
                }
            }
        }
        return List.copyOf(names);
    }

    /** The types of 2xx responses; those of errors do not say what the operation serves. */
    private static List<MediaType> responseContentTypes(Map<String, Object> operation) {
        Set<MediaType> types = new LinkedHashSet<>();
        if (operation.get("responses") instanceof Map<?, ?> responses) {
            for (Map.Entry<?, ?> response : responses.entrySet()) {
                if (String.valueOf(response.getKey()).startsWith("2") && response.getValue() instanceof Map<?, ?> r
                        && r.get("content") instanceof Map<?, ?> content) {
                    content.keySet().forEach(type -> types.add(MediaType.parseMediaType(String.valueOf(type))));
                }
            }
        }
        return List.copyOf(types);
    }

    /** All the body types that the contract declares for the operation; empty without a body. */
    private static List<MediaType> requestContentTypes(Map<String, Object> operation) {
        Set<MediaType> types = new LinkedHashSet<>();
        if (operation.get("requestBody") instanceof Map<?, ?> requestBody && requestBody.get("content") instanceof Map<?, ?> content) {
            content.keySet().forEach(type -> types.add(MediaType.parseMediaType(String.valueOf(type))));
        }
        return List.copyOf(types);
    }

    @SuppressWarnings("unchecked")
    private static String requestContentType(Map<String, Object> operation) {
        Object body = operation.get("requestBody");
        if (!(body instanceof Map<?, ?> requestBody) || !(requestBody.get("content") instanceof Map<?, ?> content)
                || content.isEmpty()) {
            return null;
        }
        return String.valueOf(((Map<String, Object>) content).keySet().iterator().next());
    }
}
