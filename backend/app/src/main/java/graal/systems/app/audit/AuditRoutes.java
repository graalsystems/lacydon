package graal.systems.app.audit;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.disabled.ContractOperations;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.PathContainer;
import org.springframework.util.MultiValueMap;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * What the audit log says about a request from its path ALONE: the contract operation
 * it targets ({@code merged.yaml}, read by {@link ContractOperations}), the action
 * ({@code /job/create}), the resource and the project.
 *
 * <h2>The naming rule</h2>
 * <p>The action follows the shape of RBAC permissions ({@code /<type>/<verb>}, {@code CommonActions}):</p>
 * <ul>
 *   <li>a <strong>collection</strong> (last segment literal, plural):
 *       {@code POST /projects/{projectId}/jobs} → {@code /job/create};</li>
 *   <li>an <strong>element</strong> (last segment variable):
 *       {@code PATCH /jobs/{jobId}} → {@code /job/edit}, {@code DELETE} → {@code /job/delete};</li>
 *   <li>an <strong>action</strong> on an element (last segment literal singular, after a
 *       variable): {@code POST /identities/{identityId}/secret} → {@code /identity/secret}.</li>
 * </ul>
 * <p>When RBAC refuses, the permission it required is authoritative, not this derivation
 * ({@code AuditTrail}).</p>
 */
public final class AuditRoutes {

    /**
     * What the path says about the request. Absent fields are {@code null}. {@code template}: the contract
     * template as it is served ({@code /api/v1/jobs/{jobId}}), never the raw path — it carries neither
     * identifiers nor caller data (structured logs, {@code RequestContextWebFilter}).
     */
    public record Route(String operationId, String action, String resourceType, String resourceId, String projectId,
                        String template) {
    }

    private record Candidate(ContractOperations.Operation operation, PathPattern pattern) {
    }

    private final List<Candidate> candidates;

    AuditRoutes(List<ContractOperations.Operation> operations) {
        PathPatternParser parser = new PathPatternParser();
        List<Candidate> list = new ArrayList<>();
        for (ContractOperations.Operation operation : operations) {
            list.add(new Candidate(operation, parser.parse(operation.route())));
        }
        // The most specific first: /jobs/{jobId}/runs before /jobs/{jobId}.
        list.sort(Comparator.comparing(Candidate::pattern, PathPattern.SPECIFICITY_COMPARATOR));
        this.candidates = List.copyOf(list);
    }

    public static AuditRoutes fromContract() {
        return new AuditRoutes(ContractOperations.load());
    }

    /** The route of the request: that of the contract if an operation matches, otherwise derived from the raw path. */
    public Route resolve(HttpMethod method, String path, MultiValueMap<String, String> query) {
        PathContainer container = PathContainer.parsePath(path);
        Candidate fallback = null;
        for (Candidate candidate : this.candidates) {
            if (!candidate.operation().method().equals(method)) {
                continue;
            }
            PathPattern.PathMatchInfo match = candidate.pattern().matchAndExtract(container);
            if (match == null) {
                continue;
            }
            String discriminant = candidate.operation().query();
            if (discriminant == null) {
                if (fallback == null) {
                    fallback = candidate;
                }
                continue;
            }
            if (matchesDiscriminant(discriminant, query)) {
                return describe(candidate.operation(), match.getUriVariables());
            }
        }
        if (fallback != null) {
            return describe(fallback.operation(), fallback.pattern().matchAndExtract(container).getUriVariables());
        }
        return describeRaw(method, path);
    }

    private static boolean matchesDiscriminant(String discriminant, MultiValueMap<String, String> query) {
        int equals = discriminant.indexOf('=');
        if (equals > 0) {
            String value = query.getFirst(discriminant.substring(0, equals));
            return value != null && value.equalsIgnoreCase(discriminant.substring(equals + 1));
        }
        for (String name : discriminant.split("\\|")) {
            if (query.containsKey(name)) {
                return true;
            }
        }
        return false;
    }

    private static Route describe(ContractOperations.Operation operation, Map<String, String> variables) {
        String[] segments = trim(operation.path()).split("/");
        String method = operation.method().name();
        String projectId = firstNonNull(variables.get("projectId"), variables.get("project_id"));
        String type;
        String verb;
        String resourceId = null;
        String last = segments[segments.length - 1];
        if (isVariable(last)) {
            type = segments.length >= 2 ? singular(segments[segments.length - 2]) : "unknown";
            verb = verbOf(method, false);
            resourceId = variables.get(name(last));
        } else if (isPlural(last) || segments.length == 1 || !isVariable(segments[segments.length - 2])) {
            type = singular(last);
            verb = verbOf(method, true);
        } else {
            // An action on an element: POST /identities/{identityId}/secret -> /identity/secret.
            type = segments.length >= 3 ? singular(segments[segments.length - 3]) : "unknown";
            verb = last.toLowerCase(Locale.ROOT);
            resourceId = variables.get(name(segments[segments.length - 2]));
        }
        if ("project".equals(type) && projectId == null) {
            projectId = resourceId;
        }
        return new Route(operation.operationId(), "/" + type + "/" + verb, type, resourceId, projectId, operation.route());
    }

    /** Outside the contract (route served without being declared): the first segment names the type. */
    private static Route describeRaw(HttpMethod method, String path) {
        String trimmed = trim(path.startsWith(ContractOperations.PREFIX) ? path.substring(ContractOperations.PREFIX.length()) : path);
        String[] segments = trimmed.isEmpty() ? new String[]{"unknown"} : trimmed.split("/");
        String type = singular(segments[0]);
        return new Route(null, "/" + type + "/" + verbOf(method.name(), segments.length == 1), type, null, null, null);
    }

    private static String verbOf(String method, boolean collection) {
        return switch (method) {
            case "POST" -> collection ? "create" : "edit";
            case "PUT", "PATCH" -> "edit";
            case "DELETE" -> "delete";
            default -> "read";
        };
    }

    private static boolean isVariable(String segment) {
        return segment.startsWith("{") && segment.endsWith("}");
    }

    private static String name(String variable) {
        String inner = variable.substring(1, variable.length() - 1);
        int colon = inner.indexOf(':');
        return colon < 0 ? inner : inner.substring(0, colon);
    }

    private static boolean isPlural(String segment) {
        return segment.endsWith("s");
    }

    /** {@code identities} → {@code identity}, {@code jobs} → {@code job}, {@code me} → {@code me}. */
    static String singular(String segment) {
        String s = segment.toLowerCase(Locale.ROOT);
        if (s.endsWith("ies") && s.length() > 3) {
            return s.substring(0, s.length() - 3) + "y";
        }
        if (s.endsWith("s") && s.length() > 1) {
            return s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static String trim(String path) {
        String p = path;
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        while (p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    private static String firstNonNull(String a, String b) {
        return Optional.ofNullable(a).orElse(b);
    }
}
