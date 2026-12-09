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
import graal.systems.iam.adapter.LocalGroupRepositoryAdapter;
import graal.systems.iam.adapter.LocalIdentityProviderRepositoryAdapter;
import graal.systems.iam.adapter.LocalIdentityRepositoryAdapter;
import graal.systems.iam.adapter.LocalUserRepositoryAdapter;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import graal.systems.iam.adapter.ScimConfigurationRepositoryAdapter;
import graal.systems.system.port.RunRetentionManagerInputPort;
import graal.systems.tenant.adapter.TenantDataPurgeAdapter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * Efface les lignes IAM d'un locataire supprime. Voir le javadoc du port
 * {@link TenantDataPurgeAdapter} : c'est lui qui porte la mesure et le raisonnement.
 *
 * <p>Chaque effacement est isole : si l'un echoue, les autres se font quand meme et la suppression
 * du locataire aboutit. Une donnee qui reste est un desagrement ; une suppression qui echoue au
 * milieu laisse un locataire a moitie mort, ce qui est pire — c'est la lecon de la creation.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TenantDataPurge implements TenantDataPurgeAdapter {

    private final LocalUserRepositoryAdapter users;
    private final LocalGroupRepositoryAdapter groups;
    private final LocalIdentityRepositoryAdapter identities;
    private final LocalIdentityProviderRepositoryAdapter identityProviders;
    /**
     * Les affectations de rôle. Mesuré le 2026-11-03 : le locataire {@code client360} supprimé laissait 32
     * {@code s_iam.role_assignment} en dev et 33 en prod. Un identifiant de locataire réutilisé en héritait :
     * des droits sur des ressources que le locataire neuf n'a pas créées, pour des principaux dont les
     * identifiants peuvent revenir.
     */
    private final RoleRepositoryAdapter roles;
    /** Les ressources du locataire (workflows, jobs, entrepôts, connexions, projets, secrets, infrastructures privées). */
    private final TenantResourcePurge resources;
    /** Lots L3 et L4 : journaux et rapports conservés des runs. Facultatif : le contexte {@code system} peut être coupé par son drapeau. */
    private final ObjectProvider<RunRetentionManagerInputPort> runRetention;
    /**
     * ADR 0121 : la configuration SCIM (empreinte du jeton). Un identifiant de locataire réutilisé ne doit pas hériter
     * d'un jeton encore accepté. Facultatif, comme la rétention : le stockage IAM peut être coupé par son drapeau.
     */
    private final ObjectProvider<ScimConfigurationRepositoryAdapter> scimConfigurations;

    @Override
    public Mono<Void> purge(Tenant tenant) {
        // Les ressources d'abord : leurs suppressions oublient leurs affectations et leur index une à une, et
        // s'appuient encore sur les lignes IAM du locataire.
        return effacer(tenant, "ressources", this.resources.purge(tenant))
                .then(effacer(tenant, "utilisateurs", this.users.deleteUsers(tenant)))
                .then(effacer(tenant, "groupes", this.groups.deleteGroups(tenant)))
                .then(effacer(tenant, "identites", this.identities.deleteIdentities(tenant)))
                .then(effacer(tenant, "fournisseurs d'identite", this.identityProviders.deleteIdentityProvider(tenant)))
                .then(effacer(tenant, "affectations de role", this.roles.deleteRoleAssignments(tenant).then()))
                .then(Mono.defer(() -> {
                    ScimConfigurationRepositoryAdapter scim = this.scimConfigurations.getIfAvailable();
                    return scim == null ? Mono.<Void>empty()
                            : effacer(tenant, "configuration SCIM", scim.deleteConfiguration(tenant.getId()).then());
                }))
                .then(Mono.defer(() -> {
                    RunRetentionManagerInputPort retention = this.runRetention.getIfAvailable();
                    return retention == null ? Mono.<Void>empty()
                            : effacer(tenant, "journaux et rapports de run", retention.forgetTenant(tenant));
                }));
    }

    private Mono<Void> effacer(Tenant tenant, String quoi, Mono<Void> action) {
        return action.onErrorResume(error -> {
            log.error("Locataire {} : les {} n'ont pas pu etre effaces, ils restent en base",
                    tenant.getId(), quoi, error);
            return Mono.empty();
        });
    }
}
