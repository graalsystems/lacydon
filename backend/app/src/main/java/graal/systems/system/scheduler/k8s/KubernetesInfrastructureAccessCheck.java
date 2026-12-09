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
 * Ce que le kubeconfig d'une infrastructure permet à graal dans son namespace d'exécution (2026-10-23).
 *
 * <h2>Les droits requis</h2>
 * <p>Ceux du Role {@code graal-scheduler} de référence ({@code deploy/install/graal-run-rbac.yaml}, copie
 * du chart {@code deploy/graal-runtime}), ni plus ni moins : un kubeconfig qui suffit à la
 * plateforme sur {@code graal-run} suffit ailleurs, et l'on ne pousse pas un exploitant à accorder plus
 * que ce que graal emploie. Deux écarts au texte de la demande, voulus : ni {@code create pods} (les pods
 * naissent du contrôleur de Jobs, graal n'en crée aucun) ni {@code list/watch secrets} (graal ne lit que
 * les Secrets de ses runs, par leur nom — le Role de référence ne les accorde pas).</p>
 *
 * <p>Indicatifs ({@code required: false}) : les Deployments (espaces de travail, endpoints, flux, jobs
 * continus) et le ResourceQuota ({@code GET /capacity}). Le ServiceAccount des pods des runs
 * ({@code graal.run.service-account}) est cherché par un vrai {@code GET} : absent, le premier run
 * échouerait à l'admission.</p>
 *
 * <p>Un client NEUF par vérification ({@link KubernetesClientFactory#usingFreshKubeClient}) : la cible
 * n'est peut-être pas encore enregistrée, et le cache des clients est éternel.</p>
 */
@Slf4j
@Component
public class KubernetesInfrastructureAccessCheck implements InfrastructureAccessCheckAdapter {

    /** Un droit demandé à l'apiserver. */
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
        // ADR 0100 : entrepôts GÉRÉS (postgresql, mysql, mariadb). Indicatifs, comme les deployments : une infrastructure
        // sans ces droits reste prête pour les runs, seul le déploiement d'un entrepôt y échoue. Les secrets sont déjà demandés.
        add(rights, "apps", "statefulsets", false, "create", "get", "list", "patch", "delete");
        add(rights, "", "persistentvolumeclaims", false, "get", "list", "delete");
        add(rights, "", "resourcequotas", false, "list");
        return List.copyOf(rights);
    }

    /**
     * ADR 0114, lot K3 (2026-11-25) : sur une infrastructure NON fiable, {@code get secrets} n'est pas requis. graal n'y
     * lit aucun Secret — ni ceux des runs (rien de la plateforme ne part vers un cluster du locataire), ni la keytab d'une
     * identité {@code cluster-secret}, que monte le KUBELET (autorisateur de nœud) ; le Role documenté pour le client ne
     * porte ni {@code get}, ni {@code list}, ni {@code watch} sur les Secrets
     * ({@code docs/guides/kerberos-keytab-chez-le-client.md}). {@code create} et {@code delete} restent requis (Secret d'un
     * run Spark réparti, ménage). Fiable : inchangé.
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
     * @param untrusted une cible NON fiable (écrite par un administrateur de locataire, ADR 0088 §4) : {@code get secrets}
     *                  y devient INDICATIF ({@link #rights(boolean)}).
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
        log.info("Vérification de {} (namespace {}) : {}", server, namespace,
                check.ready() ? "prête" : "droits manquants " + check.missing());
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
            // La PREMIÈRE question dit si l'apiserver répond à ces identifiants : sinon, rien ne sert de
            // dérouler la liste, c'est un kubeconfig injoignable (400 nommé).
            if (first || e.getCode() == 0 || e.getCode() == 401) {
                throw unreachableAt(server, e);
            }
            return new InfrastructureCheck.Check(right.verb(), right.resource(), right.group(), false, right.required(), null,
                    "selfsubjectaccessreviews: HTTP " + e.getCode());
        }
    }

    /** Le ServiceAccount des pods des runs, par un vrai GET : il doit EXISTER, pas seulement être lisible. */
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
        log.warn("Apiserver {} injoignable pour la vérification : {}", server, detail(e));
        return StandardErrorCodes.KUBECONFIG_UNREACHABLE.wrapAsException(server, reason(e));
    }

    private static InternalException unreachable(Throwable e) {
        log.warn("Client Kubernetes impossible à construire pour la vérification : {}", detail(e));
        return StandardErrorCodes.KUBECONFIG_UNREACHABLE.wrapAsException("of the kubeconfig", reason(e));
    }

    /**
     * La raison rendue à l'appelant : un code FIXE, jamais le message d'une exception (revue du 2026-10-24,
     * point 2) — {@code tls}, {@code http_<code>}, {@code server_not_allowed} (politique d'adresse rejouée à
     * la construction du client), {@code invalid_kubeconfig}, sinon {@code unreachable}. Le détail part au
     * journal du serveur ({@link #detail}).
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
     * Le détail, pour le JOURNAL seulement : la classe de la cause première, et son message s'il est SÛR
     * (réseau, TLS, délai, refus écrits ici). Une erreur d'analyse (Jackson, YAML) recopie un extrait de la
     * source — le kubeconfig, jeton compris : seule sa classe est dite.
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
