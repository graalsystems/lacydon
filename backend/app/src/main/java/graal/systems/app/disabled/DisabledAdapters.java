package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.context.annotation.Configuration;

/**
 * Bouchons des <strong>ports sans adaptateur</strong> : 501 {@code feature_disabled}, jamais 404.
 * <strong>Vide depuis le 2026-10-10</strong> : chaque port qu'elle couvrait a retrouvé un adaptateur.
 *
 * <h2>Le probleme que cela resolvait</h2>
 * <p>Quatre ports du domaine n'avaient plus aucune implementation depuis l'import par liste blanche du
 * S0 ({@code backend/IMPORT.md} §2.2) : les modules qui les portaient (VictoriaMetrics pour les
 * metriques, Elasticsearch pour la recherche, Stripe pour les moyens de paiement et les
 * transactions) etaient hors perimetre v1. Or les gestionnaires du domaine les recoivent par
 * injection <em>obligatoire</em> dans leur constructeur : sans bean, le contexte ne demarre pas du
 * tout. {@code EndpointSchedulerAdapter} les avait rejoints au chantier C3 (2026-09-27).</p>
 *
 * <p>Tous en sont sortis le 2026-10-10 :</p>
 * <ul>
 *   <li>la recherche, sur PostgreSQL ({@code R2dbcSearchOperationAdapterImpl}, ADR 0043) ;</li>
 *   <li>les metriques, releves de {@code metrics.k8s.io} ({@code R2dbcMetricRepositoryAdapterImpl}, ADR 0053) ;</li>
 *   <li>les deux ports de paiement, remplaces par le port {@code PaymentProviderAdapter}, dont le
 *   fournisseur manuel (sans service externe) est toujours monte, et Stripe quand sa cle est posee
 *   (lot L01, ADR 0036) ;</li>
 *   <li>le serving, par Deployment et Service ({@code KubernetesEndpointSchedulerAdapter}, ADR 0063) :
 *   coupe avec l'ordonnanceur, {@code DisabledModulePorts} rend le 501.</li>
 * </ul>
 *
 * <h2>Pourquoi 501 et pas un retour vide</h2>
 * <p>Renvoyer {@code Flux.empty()} serait la solution paresseuse : l'API repondrait 200 avec une
 * liste vide, et le front afficherait « aucune metrique » au lieu de « fonction non activee ».
 * Un futur port sans adaptateur se bouchonne ici, chaque methode levant
 * {@code FeatureDisabledException}, traduite en 501 par {@link FeatureDisabledWebExceptionHandler},
 * sous {@code @ConditionalOnMissingBean} pour qu'un adaptateur reel prenne la place sans qu'on touche ici.</p>
 */
@Configuration(proxyBeanMethods = false)
public class DisabledAdapters {
}
