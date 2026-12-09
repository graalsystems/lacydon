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
 * Ou tournent les charges de travail des utilisateurs.
 *
 * <h2>Ce qui a change au S3, et pourquoi c'etait un 403 garanti</h2>
 * <p>La methode s'appelait {@code getOrCreateNamespace} : elle calculait
 * {@code "tenant-" + tenant.getId()} et <strong>creait le Namespace</strong> s'il n'existait pas.
 * Trois choses la rendaient impossible sur le paved road :</p>
 * <ol>
 *   <li>{@code Namespace} est un objet <strong>cluster-scoped</strong>, et le plan est explicite :
 *       « aucun droit cluster-admin », « plus aucune creation de namespace » ;</li>
 *   <li>les droits du {@code graal-scheduler} sont bornes au seul namespace {@code graal-run} ;</li>
 *   <li>un namespace par locataire multiplie les objets a gouverner, alors que l'installation
 *       namespacee ({@code graal} pour la plateforme, {@code graal-run} pour les jobs) est un
 *       argument produit.</li>
 * </ol>
 *
 * <p>Le namespace est donc <strong>recu par configuration</strong> ({@code graal.run.namespace},
 * pose par le chart via {@code GRAAL_RUN_NAMESPACE}) et n'est jamais cree. Rien ici n'ecrit plus
 * au niveau du cluster.</p>
 *
 * <p>Repli : si la propriete est vide, on retombe sur le nom du legacy
 * {@code tenant-<id>} — <strong>sans le creer</strong>, et en le disant en WARN. Un repli qui
 * fonctionne en silence est pire qu'une panne : celui-ci se voit dans les journaux, et le pod
 * echouera a l'admission plutot que d'obtenir des droits qu'il ne devrait pas avoir.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class NamespaceUtils {

    /** Prefixe du nom de namespace par locataire du legacy. Conserve pour le repli et l'historique. */
    public static final String PREFIX = "tenant-";

    /**
     * Namespace d'execution, fourni par la plateforme. Vide = repli sur le nom du legacy.
     */
    @Setter
    @Value("${graal.run.namespace:}")
    private String runNamespace;

    /**
     * @deprecated le nom mentait : plus rien n'est cree ici. Utiliser {@link #getRunNamespace(Tenant)}.
     */
    @Deprecated(forRemoval = true)
    public String getOrCreateNamespace(KubernetesClient kubernetesClient, Tenant tenant) {
        return getRunNamespace(tenant);
    }

    /** Le namespace ou lancer les charges de travail de ce locataire. Jamais cree. */
    public String getRunNamespace(Tenant tenant) {
        if (this.runNamespace != null && !this.runNamespace.isBlank()) {
            return this.runNamespace.trim();
        }
        String legacy = PREFIX + tenant.getId();
        log.warn("graal.run.namespace n'est pas configure : repli sur le nom du legacy {}, qui ne sera PAS cree", legacy);
        return legacy;
    }

    /**
     * Le namespace où lancer les charges de ce locataire SUR CETTE CIBLE (2026-10-23) : celui que
     * l'infrastructure nomme ({@link KubernetesTarget#getNamespace()}), sinon
     * {@link #getRunNamespace(Tenant)}. Jamais créé : le kubeconfig de la cible y porte ses droits.
     */
    public String getRunNamespace(Tenant tenant, KubernetesTarget target) {
        String own = targetNamespace(target);
        return own != null ? own : getRunNamespace(tenant);
    }

    /** Le namespace que la cible nomme, ou {@code null} si elle n'en nomme pas (vide = rien). */
    public static String targetNamespace(KubernetesTarget target) {
        if (target == null || target.getNamespace() == null || target.getNamespace().isBlank()) {
            return null;
        }
        return target.getNamespace().trim();
    }

    /**
     * Le namespace de la PLATEFORME (graal-api, sa base, Keycloak) : jamais celui d'une charge servie, même sur une
     * infrastructure fiable (revue du 2026-10-26 : la séparation `graal` / `graal-run` est un périmètre réseau).
     */
    @Setter
    @Value("${graal.run.network-policy.platform-namespace:graal}")
    private String platformNamespace;

    /** Vrai pour le namespace de la plateforme et les namespaces système {@code kube-*}. */
    public boolean isPlatformOrSystemNamespace(String namespace) {
        if (namespace == null) {
            return false;
        }
        String platform = this.platformNamespace == null || this.platformNamespace.isBlank() ? "graal" : this.platformNamespace.trim();
        return namespace.equals(platform) || namespace.startsWith("kube-");
    }

    /** Un nom de namespace Kubernetes : label DNS-1123, 63 caractères au plus. */
    public static final Pattern DNS_1123_LABEL = Pattern.compile("[a-z0-9]([-a-z0-9]*[a-z0-9])?");

    public static boolean isValidNamespace(String namespace) {
        return namespace != null && namespace.length() <= 63 && DNS_1123_LABEL.matcher(namespace).matches();
    }

    /**
     * Vrai si ce namespace est celui des charges de travail de cette cible : le sien si elle en nomme
     * un (et lui seul), sinon la règle de {@link #isRunNamespace(String)}.
     */
    public boolean isRunNamespace(String namespace, KubernetesTarget target) {
        String own = targetNamespace(target);
        if (own != null) {
            return own.equals(namespace);
        }
        return isRunNamespace(namespace);
    }

    /** Vrai si ce namespace est celui des charges de travail — le configure, ou un nom du legacy. */
    public boolean isRunNamespace(String namespace) {
        if (namespace == null) {
            return false;
        }
        if (this.runNamespace != null && !this.runNamespace.isBlank()) {
            return this.runNamespace.trim().equals(namespace);
        }
        return isTenantNamespace(namespace);
    }

    /** Convention de nommage du legacy. Ne dit plus a elle seule si un namespace nous concerne. */
    public static boolean isTenantNamespace(String namespace) {
        return namespace != null && namespace.startsWith(PREFIX);
    }
}
