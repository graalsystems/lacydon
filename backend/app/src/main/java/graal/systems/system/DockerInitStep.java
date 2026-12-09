package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Une étape préalable d'un job docker ponctuel (2026-10-26) : un init-container du pod du run.
 *
 * <p>Pourquoi : un traitement réel enchaîne parfois des outils qui ne vivent pas dans la même image — client360
 * produit ses artefacts dbt dans son image, puis les fait ingérer par l'image d'ingestion d'OpenMetadata, puis publie
 * dans la sienne. Des étapes de workflow distinctes ne partagent aucun fichier ; ces étapes-ci, si : {@code /tmp}
 * et {@code /workspace} sont les volumes du pod. Elles tournent dans l'ordre, chacune jusqu'au bout, et la première
 * qui sort en erreur arrête le run (Kubernetes ne lance pas la suivante, ni le conteneur principal).</p>
 *
 * <p>Mêmes garanties que le conteneur principal : image soumise aux deux allowlists (plateforme, locataire) et
 * tirée avec {@code <clé>-pull} au besoin, PSA restricted, ressources du type d'instance, secrets du job exposés en
 * variables d'environnement avant {@code command} (le même fragment POSIX). {@code command} est le code de
 * l'utilisateur, exécuté par {@code /bin/sh -c} dans SON image, comme {@code options.command}.</p>
 */
@Data
public class DockerInitStep {

    /** Au plus : un pod porte déjà un ou deux init-containers de la plateforme. */
    public static final int MAX_STEPS = 5;

    /** Nom DNS court : il devient {@code step-<name>}, le nom de l'init-container. */
    public static final Pattern NAME = Pattern.compile("[a-z0-9]([-a-z0-9]{0,28}[a-z0-9])?");

    private String name;
    private String image;
    private String command;
    /**
     * Utilisateur de l'étape, si l'image l'exige (2026-10-26) : `ingestion-base` d'OpenMetadata n'exécute `metadata`
     * que sous son uid 1000, et le pod d'un job docker tourne sous 10001. Jamais 0 (PSA restricted : runAsNonRoot) ;
     * le groupe reste celui du pod, les volumes partagés aussi.
     */
    @JsonProperty("run_as_user")
    private Long runAsUser;

    /** Les images des étapes, dans l'ordre ; vide sans étape. */
    public static List<String> images(List<DockerInitStep> steps) {
        return steps == null ? List.of() : steps.stream().filter(s -> s != null && s.getImage() != null)
                .map(DockerInitStep::getImage).toList();
    }
}
