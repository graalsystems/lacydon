package graal.systems.billing.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.SepaMandate;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.time.Instant;

/** Les mandats SEPA déclarés au fournisseur manuel, lus pour le fichier de prélèvement (ADR 0038). */
public interface SepaMandateRepositoryAdapter {

    /** Le mandat ACTIF de cette référence dans ce locataire, IBAN descellé ; vide s'il n'existe pas ou est révoqué. */
    Mono<SepaMandate> findActiveMandate(Tenant tenant, String reference);

    /** Note une présentation : la première fixe {@code first_collection_at} (séquence FRST puis RCUR). */
    Mono<Void> markCollected(Tenant tenant, String reference, Instant when);
}
