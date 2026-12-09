package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Bridge;

import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * Ce que le domaine des ponts demande au pont YARN (ADR 0054) : la configuration d'un client Hadoop stock pour
 * un pont {@code yarn} — fichiers {@code *-site.xml} et, quand {@code withToken} (le domaine a vérifié que
 * l'appelant peut modifier le pont et utiliser son identité), le fichier de jetons et les clés S3 du bucket du pont
 * si son identité y a droit ({@link BucketKeysPort}). Implémenté par l'adaptateur du pont
 * ({@code graal.systems.system.yarn}).
 */
public interface YarnBridgeClientPort {

    /** Le fichier des clés S3 du bucket du pont ({@code AWS_*}), dans la configuration rendue. */
    String S3_FILE = "graal-s3.env";

    /**
     * @param withToken  rendre le fichier de jetons (l'appelant peut modifier le pont et utiliser son identité)
     * @param withS3Keys rendre aussi {@link #S3_FILE} si l'identité du pont y a droit (exige {@code withToken})
     */
    Mono<Map<String, String>> clientConfiguration(Tenant tenant, Bridge bridge, boolean withToken, boolean withS3Keys);
}
