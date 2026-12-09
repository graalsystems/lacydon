package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Project;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.KerberosIdentityManagerInputPort;
import graal.systems.system.port.ManagedKdcManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Optional;
import java.util.function.Function;

/**
 * Les RESSOURCES d'un locataire supprimé (contexte {@code system}) : ce que {@link TenantDataPurge} ne couvrait pas.
 *
 * <h2>Le défaut que cette classe ferme (mesuré le 2026-11-03)</h2>
 * <p>Supprimer le locataire {@code client360} effaçait son realm, ses buckets et ses lignes IAM, et laissait :
 * ses workflows PLANIFIÉS (ils auraient continué de tourner), ses jobs, son entrepôt géré (StatefulSet et PVC Ceph
 * dans le namespace du client), ses connexions, ses 26 à 28 secrets (des copies de vrais identifiants), son projet et
 * son infrastructure privée — kubeconfig scellé compris. Un identifiant de locataire réutilisé en aurait hérité. Il
 * a fallu {@code dev/smoke/client360/dev.py --retirer} pour tout retirer à la main, objet par objet.</p>
 *
 * <h2>Comment</h2>
 * <p>Par les ports des managers, pas par du SQL : chacun retire aussi ce qui va avec (objets Kubernetes et volumes de
 * l'entrepôt avec {@code purge}, valeur du coffre externe du secret, affectations, index de recherche, quotas). Les
 * droits sont ceux de l'appelant : la suppression d'un locataire est réservée à l'administrateur de la plateforme.</p>
 *
 * <p>L'ordre compte : les workflows d'abord (plus rien ne se déclenche), puis les jobs, les entrepôts (ils occupent
 * l'infrastructure), les connexions et les projets, les secrets (les jobs et connexions qui les citent sont partis),
 * les realms Kerberos déclarés (leurs identités sont parties avec les projets), le KDC géré, enfin les infrastructures
 * privées (refusées tant qu'une charge les occupe). Chaque objet est isolé : un échec est
 * journalisé et la suite continue — même règle que {@link TenantDataPurge}.</p>
 *
 * <p>Chaque port est facultatif : le contexte {@code system} peut être coupé par son drapeau.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TenantResourcePurge {

    /** Une page : un locataire réel en compte quelques dizaines (client360 : 4 workflows, 26 secrets). */
    static final int PAGE = 500;

    private final ObjectProvider<WorkflowManagerInputPort> workflows;
    private final ObjectProvider<JobManagerInputPort> jobs;
    private final ObjectProvider<DataWarehouseManagerInputPort> warehouses;
    private final ObjectProvider<DataConnectionManagerInputPort> connections;
    private final ObjectProvider<ProjectManagerInputPort> projects;
    private final ObjectProvider<SecretManagerInputPort> secrets;
    private final ObjectProvider<InfrastructureManagerInputPort> infrastructures;
    /** Le KDC Kerberos géré (ADR 0114) : ses objets vivent dans une infrastructure privée, retirée juste après. */
    private final ObjectProvider<ManagedKdcManagerInputPort> kdcs;
    /**
     * ADR 0114, lot K2 : les realms Kerberos DÉCLARÉS du locataire, après ses projets (leurs identités partent avec eux,
     * {@code ProjectManager}) — un realm désigné par une identité restante est refusé (409) et journalisé.
     */
    private final ObjectProvider<KerberosIdentityManagerInputPort> kerberosRealms;

    public Mono<Void> purge(Tenant tenant) {
        return with(this.workflows, port -> chacun(tenant, "workflow",
                port.findWorkflows(tenant, PageRequest.of(0, PAGE)).flatMapIterable(p -> p.getContent()).map(w -> w.getId()),
                id -> port.deleteWorkflowById(tenant, id)))
                .then(with(this.jobs, port -> chacun(tenant, "job",
                        port.findAllJobs(tenant, Optional.empty()).map(j -> j.getId()),
                        id -> port.deleteJobByJobId(tenant, id))))
                .then(with(this.warehouses, port -> chacun(tenant, "entrepot",
                        port.findDataWarehouses(tenant, PageRequest.of(0, PAGE)).flatMapIterable(p -> p.getContent()).map(w -> w.getId()),
                        id -> port.deleteDataWarehouseById(tenant, id, true))))
                .then(with(this.projects, port -> port.findProjects(tenant).collectList()
                        .onErrorResume(error -> {
                            log.error("Locataire {} : projets illisibles, ni leurs connexions ni eux ne sont retires", tenant.getId(), error);
                            return Mono.just(java.util.List.of());
                        })
                        .flatMap(list -> with(this.connections, c -> Flux.fromIterable(list)
                                .concatMap(project -> chacun(tenant, "connexion",
                                        c.findConnections(tenant, project).map(x -> x.getId()),
                                        id -> c.deleteConnection(tenant, project, id)))
                                .then())
                                .then(chacun(tenant, "projet", Flux.fromIterable(list).map(Project::getId),
                                        id -> port.deleteProjectById(tenant, id))))))
                // Revue sécurité de #941, n° 3 : juste avant les realms, TOUTES les identités du locataire (par tenant_id),
                // quel que soit le sort de la purge de chaque projet (ProjectManager avale son échec) — sinon un realm
                // encore désigné resterait (409).
                .then(with(this.kerberosRealms, port -> port.internalPurgeTenantIdentities(tenant)
                        .doOnNext(n -> log.info("Locataire {} : {} identité(s) Kerberos retirée(s)", tenant.getId(), n))
                        .onErrorResume(error -> {
                            log.error("Locataire {} : identités Kerberos non retirées, leurs realms restent", tenant.getId(), error);
                            return Mono.empty();
                        })
                        .then()))
                .then(with(this.kerberosRealms, port -> chacun(tenant, "realm Kerberos",
                        port.findRealms(tenant).filter(r -> !r.isManaged()).map(r -> r.getId()),
                        id -> port.deleteRealm(tenant, id))))
                .then(with(this.kdcs, port -> port.deleteKdc(tenant)
                        .doOnNext(deleted -> log.info("Locataire {} : KDC Kerberos géré retiré", tenant.getId()))
                        .onErrorResume(error -> {
                            log.error("Locataire {} : KDC Kerberos géré non retiré, ses objets et sa clé racine restent", tenant.getId(), error);
                            return Mono.empty();
                        })
                        .then()))
                .then(with(this.secrets, port -> chacun(tenant, "secret",
                        port.findSecrets(tenant).map(s -> s.getId()),
                        id -> port.deleteSecretById(tenant, id))))
                .then(with(this.infrastructures, port -> port.deletePrivateInfrastructuresOfTenant(tenant)
                        .doOnNext(n -> log.info("Locataire {} : {} infrastructure(s) privee(s) retiree(s)", tenant.getId(), n))
                        .onErrorResume(error -> {
                            log.error("Locataire {} : infrastructures privees non retirees, elles restent en base", tenant.getId(), error);
                            return Mono.empty();
                        })
                        .then()));
    }

    private static <P> Mono<Void> with(ObjectProvider<P> provider, Function<P, Mono<Void>> action) {
        return Mono.defer(() -> {
            P port = provider.getIfAvailable();
            return port == null ? Mono.<Void>empty() : action.apply(port);
        });
    }

    /** Retire chaque objet listé ; un échec de la liste ou d'un objet est journalisé, la suite continue. */
    private static Mono<Void> chacun(Tenant tenant, String quoi, Flux<String> ids, Function<String, Mono<?>> delete) {
        return ids
                .onErrorResume(error -> {
                    log.error("Locataire {} : liste des {}s illisible, ils restent", tenant.getId(), quoi, error);
                    return Flux.empty();
                })
                .collectList()
                .flatMapMany(Flux::fromIterable)
                .concatMap(id -> delete.apply(id)
                        .then(Mono.just(1))
                        .onErrorResume(error -> {
                            log.error("Locataire {} : {} {} non retire, il reste", tenant.getId(), quoi, id, error);
                            return Mono.just(0);
                        }))
                .reduce(0, Integer::sum)
                .doOnNext(n -> log.info("Locataire {} : {} {}(s) retire(s)", tenant.getId(), n, quoi))
                .then();
    }
}
