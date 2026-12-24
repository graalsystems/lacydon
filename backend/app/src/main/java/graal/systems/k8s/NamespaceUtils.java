package graal.systems.k8s;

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

import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.regex.Pattern;

/**
 * Where the users' workloads run.
 *
 * <h2>What changed in S3, and why it was a guaranteed 403</h2>
 * <p>The method was called {@code getOrCreateNamespace}: it computed
 * {@code "tenant-" + tenant.getId()} and <strong>created the Namespace</strong> if it did not exist.
 * Three things made it impossible on the paved road:</p>
 * <ol>
 *   <li>{@code Namespace} is a <strong>cluster-scoped</strong> object, and the plan is explicit:
 *       "no cluster-admin permission", "no more namespace creation";</li>
 *   <li>the permissions of {@code graal-scheduler} are limited to the single namespace {@code graal-run};</li>
 *   <li>one namespace per tenant multiplies the objects to govern, whereas the namespaced
 *       installation ({@code graal} for the platform, {@code graal-run} for jobs) is a
 *       product argument.</li>
 * </ol>
 *
 * <p>The namespace is therefore <strong>received through configuration</strong> ({@code graal.run.namespace},
 * set by the chart via {@code GRAAL_RUN_NAMESPACE}) and is never created. Nothing here writes at
 * cluster level anymore.</p>
 *
 * <p>Fallback: if the property is empty, we fall back to the legacy name
 * {@code tenant-<id>} — <strong>without creating it</strong>, and saying so in a WARN. A fallback that
 * works silently is worse than an outage: this one shows in the logs, and the pod
 * will fail at admission rather than obtain permissions it should not have.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class NamespaceUtils {

    /** Prefix of the legacy per-tenant namespace name. Kept for the fallback and for history. */
    public static final String PREFIX = "tenant-";

    /**
     * Execution namespace, provided by the platform. Empty = fallback to the legacy name.
     */
    @Setter
    @Value("${graal.run.namespace:}")
    private String runNamespace;

    /**
     * @deprecated the name lied: nothing is created here anymore. Use {@link #getRunNamespace(Tenant)}.
     */
    @Deprecated(forRemoval = true)
    public String getOrCreateNamespace(KubernetesClient kubernetesClient, Tenant tenant) {
        return getRunNamespace(tenant);
    }

    /** The namespace where this tenant's workloads are launched. Never created. */
    public String getRunNamespace(Tenant tenant) {
        if (this.runNamespace != null && !this.runNamespace.isBlank()) {
            return this.runNamespace.trim();
        }
        String legacy = PREFIX + tenant.getId();
        log.warn("graal.run.namespace is not configured: falling back to the legacy name {}, which will NOT be created", legacy);
        return legacy;
    }

    /**
     * The namespace where this tenant's workloads are launched ON THIS TARGET (2026-10-23): the one the
     * infrastructure names ({@link KubernetesTarget#getNamespace()}), otherwise
     * {@link #getRunNamespace(Tenant)}. Never created: the target's kubeconfig carries its permissions there.
     */
    public String getRunNamespace(Tenant tenant, KubernetesTarget target) {
        String own = targetNamespace(target);
        return own != null ? own : getRunNamespace(tenant);
    }

    /** The namespace the target names, or {@code null} if it names none (empty = nothing). */
    public static String targetNamespace(KubernetesTarget target) {
        if (target == null || target.getNamespace() == null || target.getNamespace().isBlank()) {
            return null;
        }
        return target.getNamespace().trim();
    }

    /**
     * The PLATFORM namespace (graal-api, its database, Keycloak): never that of a served workload, even on a
     * trusted infrastructure (review of 2026-10-26: the `graal` / `graal-run` separation is a network perimeter).
     */
    @Setter
    @Value("${graal.run.network-policy.platform-namespace:graal}")
    private String platformNamespace;

    /** True for the platform namespace and the {@code kube-*} system namespaces. */
    public boolean isPlatformOrSystemNamespace(String namespace) {
        if (namespace == null) {
            return false;
        }
        String platform = this.platformNamespace == null || this.platformNamespace.isBlank() ? "graal" : this.platformNamespace.trim();
        return namespace.equals(platform) || namespace.startsWith("kube-");
    }

    /** A Kubernetes namespace name: DNS-1123 label, 63 characters at most. */
    public static final Pattern DNS_1123_LABEL = Pattern.compile("[a-z0-9]([-a-z0-9]*[a-z0-9])?");

    public static boolean isValidNamespace(String namespace) {
        return namespace != null && namespace.length() <= 63 && DNS_1123_LABEL.matcher(namespace).matches();
    }

    /**
     * True if this namespace is that of the workloads of this target: its own if it names one
     * (and only that one), otherwise the rule of {@link #isRunNamespace(String)}.
     */
    public boolean isRunNamespace(String namespace, KubernetesTarget target) {
        String own = targetNamespace(target);
        if (own != null) {
            return own.equals(namespace);
        }
        return isRunNamespace(namespace);
    }

    /** True if this namespace is that of the workloads — the configured one, or a legacy name. */
    public boolean isRunNamespace(String namespace) {
        if (namespace == null) {
            return false;
        }
        if (this.runNamespace != null && !this.runNamespace.isBlank()) {
            return this.runNamespace.trim().equals(namespace);
        }
        return isTenantNamespace(namespace);
    }

    /** Legacy naming convention. No longer says on its own whether a namespace concerns us. */
    public static boolean isTenantNamespace(String namespace) {
        return namespace != null && namespace.startsWith(PREFIX);
    }
}
