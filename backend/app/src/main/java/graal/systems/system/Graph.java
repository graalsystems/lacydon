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

import graal.systems.core.Metadata;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import java.io.Serializable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

@Data
public class Graph implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    /**
     * The graph name.
     */
    private String name;
    /**
     * The graph version.
     */
    private String version;
    /**
     * A description.
     */
    private String description;
    /**
     * The graph owner.
     */
    private String owner;
    /**
     * The graph type.
     */
    private String type;

    /**
     * Represent the instant of the creation of this graph.
     */
    private Instant created;
    /**
     * Represent the instant when the graph has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the graph.
     */
    private Metadata metadata;

    /**
     * Modes d'execution possibles de ce graphe — S3, arbitrage 3 du contrat.
     *
     * <p>Le legacy stockait cette information dans {@code metadata.compatible_framework} : une
     * map {@code framework -> booleen} que l'editeur posait a partir de la reponse du service
     * low-code ({@code FrameworkVisitor.frameworks_list}). Rien ne la declarait, donc la console
     * React a du figer {@code ['pyspark', 'pandas']} faute de mieux.</p>
     *
     * <p>Ce champ est la <strong>projection typee</strong> de cette meme donnee. Le stockage ne
     * change pas : la source de verite reste {@code metadata}, qui est persistee en JSON. Le
     * getter la derive quand le champ n'a pas ete pose explicitement, et le setter l'y reecrit,
     * si bien qu'un aller-retour par l'API conserve la valeur.</p>
     */
    @Transient
    private List<String> compatibleFramework;

    /** Cle historique dans {@code metadata}. */
    private static final String COMPATIBLE_FRAMEWORK = "compatible_framework";

    public List<String> getCompatibleFramework() {
        if (this.compatibleFramework != null) {
            return this.compatibleFramework;
        }
        return fromMetadata(this.metadata);
    }

    public void setCompatibleFramework(List<String> compatibleFramework) {
        this.compatibleFramework = compatibleFramework;
        if (compatibleFramework != null) {
            if (this.metadata == null) {
                this.metadata = new Metadata();
            }
            this.metadata.set(COMPATIBLE_FRAMEWORK, new ArrayList<>(compatibleFramework));
        }
    }

    /**
     * Deux formes ont circule et les deux doivent se lire :
     * <ul>
     *   <li>la map du legacy, {@code {"pyspark": true, "flink": false}} — on ne garde que les
     *       vrais, c'est ce que faisait {@code job-new.component.ts} ;</li>
     *   <li>la liste du service low-code, {@code ["pyspark", "pandas"]}.</li>
     * </ul>
     * {@code null} si la cle est absente : le champ disparait alors de la reponse, il ne devient
     * pas un tableau vide qui ferait croire « aucun mode possible ».
     */
    static List<String> fromMetadata(Metadata metadata) {
        if (metadata == null) {
            return null;
        }
        Object raw = metadata.any().get(COMPATIBLE_FRAMEWORK);
        if (raw == null) {
            return null;
        }
        List<String> frameworks = new ArrayList<>();
        if (raw instanceof Map<?, ?> map) {
            map.forEach((key, value) -> {
                if (Boolean.TRUE.equals(value) || "true".equalsIgnoreCase(String.valueOf(value))) {
                    frameworks.add(String.valueOf(key));
                }
            });
        } else if (raw instanceof Iterable<?> iterable) {
            iterable.forEach(value -> {
                if (value != null) {
                    frameworks.add(String.valueOf(value));
                }
            });
        } else {
            frameworks.add(String.valueOf(raw));
        }
        Collections.sort(frameworks);
        return frameworks;
    }

    @Transient
    public boolean isNew() {
        return true;
    }

}
