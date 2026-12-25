package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.InfrastructureCheck;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.InfrastructureAccessCheckAdapter;
import io.fabric8.kubernetes.api.model.ServiceAccount;
import io.fabric8.kubernetes.api.model.authorization.v1.SelfSubjectAccessReview;
import io.fabric8.kubernetes.api.model.authorization.v1.SelfSubjectAccessReviewBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;

/**
 * What the kubeconfig of an infrastructure allows graal to do in its execution namespace (2026-10-23).
 *
 * <h2>The required permissions</h2>
 * <p>Those of the reference {@code graal-scheduler} Role ({@code deploy/install/graal-run-rbac.yaml}, copy
 * of the {@code deploy/graal-runtime} chart), no more and no less: a kubeconfig that is enough for the
 * platform on {@code graal-run} is enough elsewhere, and we do not push an operator to grant more
 * than what graal uses. Two deliberate deviations from the text of the request: neither {@code create pods}
 * (pods are born of the Job controller, graal creates none) nor {@code list/watch secrets} (graal only reads
 * the Secrets of its runs, by name — the reference Role does not grant them).</p>
 *
 * <p>Indicative ({@code required: false}): the Deployments (workspaces, endpoints, streams, continuous
 * jobs), what the managed warehouses need (StatefulSets, volumes, {@code patch secrets}) and the ResourceQuota
 * ({@code GET /capacity}): an infrastructure without them runs programs, and only that service fails on it. The
 * ServiceAccount of the run pods ({@code graal.run.service-account}) is looked up with a real {@code GET}: absent,
 * the first run would fail at admission.</p>
 *
 * <p>A NEW client per check ({@link KubernetesClientFactory#usingFreshKubeClient}): the target
 * may not be registered yet, and the client cache is eternal.</p>
 */
@Slf4j
@Component
public class KubernetesInfrastructureAccessCheck implements InfrastructureAccessCheckAdapter {

    /** A permission asked of the apiserver. */
    record Right(String verb, String group, String resource, boolean required) {
    }

    static final List<Right> RIGHTS = rights();

    private static List<Right> rights() {
        List<Right> rights = new ArrayList<>();
        add(rights, "batch", "jobs", true, "create", "get", "list", "watch", "delete");
        add(rights, "", "pods", true, "get", "list", "watch", "delete");
        add(rights, "", "pods/log", true, "get");
        add(rights, "", "configmaps", true, "create", "get", "list", "watch", "delete");
        add(rights, "", "secrets", true, "create", "get", "delete");
        add(rights, "", "services", true, "create", "get", "list", "watch", "delete");
        add(rights, "networking.k8s.io", "networkpolicies", true, "create", "get", "list", "watch", "delete");
        add(rights, "", "events", true, "list", "watch");
        add(rights, "apps", "deployments", false, "create", "get", "list", "watch", "patch", "delete");
        // ADR 0100: MANAGED warehouses (postgresql, mysql, mariadb). Indicative, like the deployments: an infrastructure
        // without these permissions remains ready for runs, only deploying a warehouse on it fails. Secrets are
        // already requested.
        add(rights, "apps", "statefulsets", false, "create", "get", "list", "patch", "delete");
        add(rights, "", "persistentvolumeclaims", false, "get", "list", "delete");
        add(rights, "", "resourcequotas", false, "list");
        // Indicative too. ADR 0113: a dedicated SQL engine that was stopped starts again with a rewritten Secret (option
        // `managedSqlEngines` of the chart). And a run born suspended is resumed by a patch (`graal.run.suspend-until-secrets`,
        // kerberized members).
        add(rights, "", "secrets", false, "patch");
        add(rights, "batch", "jobs", false, "patch");
        return List.copyOf(rights);
    }

    /**
     * ADR 0114, lot K3 (2026-11-25): on an UNTRUSTED infrastructure, {@code get secrets} is not required. graal
     * reads no Secret there — neither the runs' (nothing from the platform goes to a tenant cluster), nor the
     * keytab of a {@code cluster-secret} identity, which the KUBELET mounts (node authorizer); the Role
     * documented for the customer carries neither {@code get}, nor {@code list}, nor {@code watch} on Secrets
     * ({@code docs/guides/kerberos-keytab-on-premises.md}). {@code create} and {@code delete} remain required
     * (Secret of a distributed Spark run, cleanup). Trusted: unchanged.
     */
    static List<Right> rights(boolean untrusted) {
        if (!untrusted) {
            return RIGHTS;
        }
        return RIGHTS.stream()
                .map(r -> "secrets".equals(r.resource()) && "get".equals(r.verb()) ? new Right(r.verb(), r.group(), r.resource(), false) : r)
                .toList();
    }

    private static void add(List<Right> rights, String group, String resource, boolean required, String... verbs) {
        for (String verb : verbs) {
            rights.add(new Right(verb, group, resource, required));
        }
    }

    private final KubernetesClientFactory kubernetesClientFactory;
    private final NamespaceUtils namespaceUtils;
    private final String serviceAccount;

    @Autowired
    public KubernetesInfrastructureAccessCheck(KubernetesClientFactory kubernetesClientFactory,
                                              NamespaceUtils namespaceUtils,
                                              @Value("${graal.run.service-account:graal-runner}") String serviceAccount) {
        this.kubernetesClientFactory = kubernetesClientFactory;
        this.namespaceUtils = namespaceUtils;
        this.serviceAccount = StringUtils.defaultIfBlank(serviceAccount, "graal-runner").trim();
    }

    @Override
    public Mono<InfrastructureCheck> check(Tenant tenant, KubernetesTarget target) {
        String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
        boolean untrusted = target != null && target.isUntrusted();
        return this.kubernetesClientFactory.usingFreshKubeClient(target, client -> review(client, namespace, untrusted))
                .onErrorMap(e -> !(e instanceof InternalException), e -> unreachable(e));
    }

    InfrastructureCheck review(KubernetesClient client, String namespace) {
        return review(client, namespace, false);
    }

    /**
     * @param untrusted an UNTRUSTED target (written by a tenant administrator, ADR 0088 §4): {@code get secrets}
     *                  becomes INDICATIVE there ({@link #rights(boolean)}).
     */
    InfrastructureCheck review(KubernetesClient client, String namespace, boolean untrusted) {
        String server = client.getMasterUrl() == null ? "?" : client.getMasterUrl().toString();
        List<InfrastructureCheck.Check> checks = new ArrayList<>();
        boolean first = true;
        for (Right right : rights(untrusted)) {
            checks.add(review(client, server, namespace, right, first));
            first = false;
        }
        checks.add(serviceAccount(client, server, namespace));
        InfrastructureCheck check = new InfrastructureCheck(namespace, server, checks, InfrastructureCheck.allRequiredAllowed(checks));
        log.info("Check of {} (namespace {}): {}", server, namespace,
                check.ready() ? "ready" : "missing permissions " + check.missing());
        return check;
    }

    private InfrastructureCheck.Check review(KubernetesClient client, String server, String namespace, Right right, boolean first) {
        String[] parts = right.resource().split("/", 2);
        SelfSubjectAccessReview request = new SelfSubjectAccessReviewBuilder()
                .withNewSpec()
                .withNewResourceAttributes()
                .withNamespace(namespace)
                .withVerb(right.verb())
                .withGroup(right.group())
                .withResource(parts[0])
                .withSubresource(parts.length > 1 ? parts[1] : null)
                .endResourceAttributes()
                .endSpec()
                .build();
        try {
            SelfSubjectAccessReview answer = client.authorization().v1().selfSubjectAccessReview().create(request);
            boolean allowed = answer != null && answer.getStatus() != null && Boolean.TRUE.equals(answer.getStatus().getAllowed());
            String reason = answer == null || answer.getStatus() == null || allowed ? null
                    : StringUtils.trimToNull(StringUtils.abbreviate(answer.getStatus().getReason(), 200));
            return new InfrastructureCheck.Check(right.verb(), right.resource(), right.group(), allowed, right.required(), null, reason);
        } catch (KubernetesClientException e) {
            // The FIRST question tells whether the apiserver answers these credentials: otherwise, there is no point
            // going through the list, it is an unreachable kubeconfig (explicit 400).
            if (first || e.getCode() == 0 || e.getCode() == 401) {
                throw unreachableAt(server, e);
            }
            return new InfrastructureCheck.Check(right.verb(), right.resource(), right.group(), false, right.required(), null,
                    "selfsubjectaccessreviews: HTTP " + e.getCode());
        }
    }

    /** The ServiceAccount of the run pods, with a real GET: it must EXIST, not only be readable. */
    private InfrastructureCheck.Check serviceAccount(KubernetesClient client, String server, String namespace) {
        try {
            ServiceAccount found = client.serviceAccounts().inNamespace(namespace).withName(this.serviceAccount).get();
            return new InfrastructureCheck.Check("get", "serviceaccounts", "", found != null, true, this.serviceAccount,
                    found == null ? "absent" : null);
        } catch (KubernetesClientException e) {
            if (e.getCode() == 0 || e.getCode() == 401) {
                throw unreachableAt(server, e);
            }
            return new InfrastructureCheck.Check("get", "serviceaccounts", "", false, true, this.serviceAccount,
                    e.getCode() == 403 ? "forbidden" : "HTTP " + e.getCode());
        }
    }

    private static InternalException unreachableAt(String server, Throwable e) {
        log.warn("Apiserver {} unreachable for the check: {}", server, detail(e));
        return StandardErrorCodes.KUBECONFIG_UNREACHABLE.wrapAsException(server, reason(e));
    }

    private static InternalException unreachable(Throwable e) {
        log.warn("Unable to build a Kubernetes client for the check: {}", detail(e));
        return StandardErrorCodes.KUBECONFIG_UNREACHABLE.wrapAsException("of the kubeconfig", reason(e));
    }

    /**
     * The reason returned to the caller: a FIXED code, never an exception's message (review of 2026-10-24,
     * item 2) — {@code tls}, {@code http_<code>}, {@code server_not_allowed} (address policy replayed at
     * client construction), {@code invalid_kubeconfig}, otherwise {@code unreachable}. The detail goes to the
     * server log ({@link #detail}).
     */
    static String reason(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof KubernetesClientException k && k.getCode() > 0) {
                return "http_" + k.getCode();
            }
            if (t instanceof javax.net.ssl.SSLException || t instanceof java.security.cert.CertificateException) {
                return "tls";
            }
            if (t instanceof graal.systems.k8s.KubeconfigServerPolicy.RefusedServerException) {
                return "server_not_allowed";
            }
            if (t instanceof IllegalArgumentException && t.getMessage() != null
                    && (t.getMessage().startsWith("Kubeconfig refused") || t.getMessage().startsWith("context '"))) {
                return "invalid_kubeconfig";
            }
        }
        return "unreachable";
    }

    /**
     * The detail, for the LOG only: the class of the root cause, and its message if it is SAFE
     * (network, TLS, timeout, refusals written here). A parsing error (Jackson, YAML) copies an excerpt of the
     * source — the kubeconfig, token included: only its class is said.
     */
    static String detail(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        boolean safe = root instanceof java.net.SocketException || root instanceof java.net.UnknownHostException
                || root instanceof java.net.SocketTimeoutException || root instanceof javax.net.ssl.SSLException
                || root instanceof java.util.concurrent.TimeoutException
                || root instanceof graal.systems.k8s.KubeconfigServerPolicy.RefusedServerException
                || (root instanceof IllegalArgumentException && root.getMessage() != null
                && (root.getMessage().startsWith("Kubeconfig refused") || root.getMessage().startsWith("context '")))
                || (root instanceof IllegalStateException && root.getMessage() != null && root.getMessage().startsWith("Mode in-cluster"));
        String message = safe && root.getMessage() != null ? ": " + root.getMessage().replaceAll("\\s+", " ") : "";
        return StringUtils.abbreviate(root.getClass().getSimpleName() + message, 200);
    }
}
