package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ResourceUsageSample;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

/**
 * L'écriture des relevés d'usage des pods de {@code graal-run} (ADR 0053), leur cumul horaire et leur
 * rétention (mise à jour du 2026-10-19). Un relevé déjà écrit pour le même pod et le même pas est
 * ignoré : rejouer un pas ne double rien. Cumuler deux fois la même heure la RÉÉCRIT (upsert) : rejouer
 * un cumul ne double rien non plus.
 */
public interface ResourceUsageRepositoryAdapter {

    /** @return le nombre de lignes réellement écrites */
    Mono<Long> saveSamples(List<ResourceUsageSample> samples);

    /** La fin (exclue) de la dernière heure cumulée, tous locataires confondus ; vide sans aucun cumul. */
    Mono<Instant> rolledUpUntil();

    /** L'instant du premier relevé fin à partir de {@code from} (inclus) ; vide s'il n'y en a pas. */
    Mono<Instant> firstSampleSince(Instant from);

    /**
     * Cumule les relevés fins de l'heure {@code [hour, hour + 1 h)}, tous locataires, à chaque niveau
     * de périmètre lu par le contrat (run, espace, endpoint, job, projet, locataire). Upsert : la ligne
     * d'une heure déjà cumulée est remplacée, jamais additionnée.
     *
     * @return le nombre de lignes de cumul écrites
     */
    Mono<Long> rollUpHour(Instant hour);

    /** Retire au plus {@code limit} relevés fins antérieurs à {@code before} ; @return le nombre retiré. */
    Mono<Long> purgeSamplesBefore(Instant before, int limit);

    /** Retire au plus {@code limit} lignes de cumul d'heures antérieures à {@code before} ; @return le nombre retiré. */
    Mono<Long> purgeHourlyBefore(Instant before, int limit);
}
