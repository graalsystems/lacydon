package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** Le rapport d'un import Oozie (ADR 0105, lot H5) : ce qui est (ou serait) créé, et ce qui n'est pas traduit. */
@Data
public class OozieImportReport {
    private boolean dryRun;
    private Imported workflow;
    private List<Imported> jobs = new ArrayList<>();
    /** Le cron du workflow, traduit du coordinateur ; absent sans coordinateur. */
    private String schedule;
    private String timezone;
    private List<Untranslated> untranslated = new ArrayList<>();
    /** Les {@code ${…}} sans valeur dans {@code properties}, laissés tels quels. */
    private List<String> unresolved = new ArrayList<>();
    /** Les jars et fichiers cités par le workflow, absents de {@code libraries} et {@code files}. */
    private List<String> missing = new ArrayList<>();
    /** Les actions du workflow, et celles traduites en jobs. */
    private int actions;
    private int translatedActions;

    /** Un objet graal créé, mis à jour, ou prévu (essai à blanc : sans {@code id}). */
    @Data
    public static class Imported {
        private String name;
        private String type;
        private String id;
        private Boolean created;
        /** Le nœud Oozie d'origine. */
        private String node;
    }

    /** Un élément Oozie non traduit, et pourquoi. */
    @Data
    public static class Untranslated {
        private String node;
        private String type;
        private String reason;

        public static Untranslated of(String node, String type, String reason) {
            Untranslated u = new Untranslated();
            u.setNode(node);
            u.setType(type);
            u.setReason(reason);
            return u;
        }
    }
}
