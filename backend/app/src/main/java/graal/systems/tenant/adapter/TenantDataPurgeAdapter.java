package graal.systems.tenant.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

/**
 * Ce qu'il faut effacer AILLEURS quand un locataire disparait.
 *
 * <h2>Le defaut que ce port ferme</h2>
 * <p>Supprimer un locataire supprimait son realm Keycloak, ses buckets et sa ligne
 * {@code s_tenant.tenant} — et laissait derriere lui toutes ses lignes IAM. Mesure du 2026-09-26 :
 * trois locataires supprimes, trois {@code s_iam.user} orphelins.</p>
 *
 * <p>Ce n'est pas qu'une fuite de lignes. Les identifiants de locataire se REUTILISENT — la
 * repetition d'une demonstration recree {@code energie-demo} a chaque fois. Le locataire neuf
 * herite alors des utilisateurs de l'ancien : des lignes dont le {@code remote_user_id} designe un
 * compte Keycloak detruit. Tout ce qui exige une vraie connexion echoue alors en
 * {@code invalid_grant — Invalid user credentials}, et rien ne dit pourquoi : cote API
 * l'utilisateur existe. C'est exactement ce qui a fait echouer le seed de demonstration.</p>
 *
 * <h2>Pourquoi un port, et pas un appel direct</h2>
 * <p>{@code tenant/domain} ne depend pas de {@code iam}, et ne doit pas commencer a en dependre :
 * le sens des fleches est ce qui a permis le collapse. L'implementation vit dans le module
 * d'assemblage ({@code app}), seul endroit qui voie les deux — meme forme que
 * {@code graal.systems.app.bridge.TenantRegistryBridges}.</p>
 *
 * <p>Il est <strong>facultatif</strong> : sans implementation, la suppression se comporte comme
 * avant. C'est ce qui permet de le brancher sans toucher aux tests des modules.</p>
 */
public interface TenantDataPurgeAdapter {

    /**
     * Efface les donnees du locataire portees par les autres modules. Ne doit JAMAIS echouer la
     * suppression du locataire : l'appelant journalise et continue.
     */
    Mono<Void> purge(Tenant tenant);
}
