package graal.systems.system.adapter;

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

import graal.systems.system.Infrastructure;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface InfrastructureRepositoryAdapter {

    Flux<Infrastructure> findInfrastructures(Tenant tenant);

    Mono<Infrastructure> findInfrastructureById(Tenant tenant, String id);

    Mono<Infrastructure> updateInfrastructure(Tenant tenant, Infrastructure infrastructure);

    Mono<Infrastructure> createInfrastructure(Tenant tenant, Infrastructure infrastructure);

    /** {@code true} si une ligne a été supprimée ; {@code tenant} nul = une infrastructure globale. */
    Mono<Boolean> deleteInfrastructure(Tenant tenant, Infrastructure infrastructure);

    /**
     * Le locataire PROPRIÉTAIRE de l'infrastructure (2026-10-23) : son identifiant pour une infrastructure
     * privée, chaîne vide pour une infrastructure globale (partagée), vide si elle n'existe pas. Sert à la
     * règle « qui peut poser un kubeconfig » et au suivi des runs, qui n'accepte d'une infrastructure
     * privée que les runs de son locataire.
     */
    Mono<String> findOwnerTenantId(String id);

    /** Espaces de travail, endpoints, flux et entrepôts posés sur cette infrastructure, tous locataires (2026-10-24). */
    Mono<Long> countWorkloads(String id);

    /**
     * ADR 0114, lot K3 : les AUTRES infrastructures (tous locataires, globales comprises) dont la cible nomme ce
     * {@code namespace} (champ en clair de {@code target}, jamais le kubeconfig d'une autre) SUR LE MÊME CLUSTER — empreinte
     * {@code cluster_fingerprint} (revue sécurité de #954, mineur 2), comptées à part selon leur locataire. L'empreinte de
     * {@code infrastructure} elle-même : calculée de sa cible si elle se lit, sinon celle de sa ligne. Un Secret de ce
     * namespace ne porte une identité Kerberos {@code cluster-secret} que si aucune autre infrastructure n'y lance de runs.
     */
    Mono<graal.systems.system.KerberosClusterSecrets.NamespaceSharing> namespaceSharing(Infrastructure infrastructure, String namespace);
}
