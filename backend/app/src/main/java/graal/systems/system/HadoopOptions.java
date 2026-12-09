package graal.systems.system;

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

import lombok.Data;

/**
 * Les options d'un job {@code hadoop} « brut » (legacy) : un client externe déposait {@code job.xml} dans
 * le staging du datalake du locataire, l'init-container {@code fetch-job-xml} le récupérait. Ce type est
 * <strong>coupé</strong> (2026-11-03, chantier 7c, {@code docs/handoff/preuve-hadoop-staging-sts.md}) : jamais
 * utilisé, image d'init {@code amazon/aws-cli} hors Harbor (refusée par Kyverno APRÈS l'appel STS), label
 * {@code graal.systems/x-hadoop-job-id} d'un ancien client exigé. Le pont YARN et {@code apachehadoop} /
 * {@code apachemapreduce} couvrent le besoin. La classe reste pour lire le contrat et les jobs déjà stockés ;
 * toute création, mise à jour, lancement ou exécution répond <strong>501 {@code feature_disabled}</strong>
 * ({@value #FEATURE}), avant tout identifiant.
 */
@Data
public class HadoopOptions extends Options {

    /** La fonction que nomme la réponse 501 d'un job {@code hadoop} brut. */
    public static final String FEATURE = "job-type/hadoop";

    private String applicationType;
    private String applicationId;
    private String jobId;
    private String command;
    private String containerInstanceType;
}
