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

/** The report of an Oozie import (ADR 0105, lot H5): what is (or would be) created, and what is not translated. */
@Data
public class OozieImportReport {
    private boolean dryRun;
    private Imported workflow;
    private List<Imported> jobs = new ArrayList<>();
    /** The workflow cron, translated from the coordinator; absent without a coordinator. */
    private String schedule;
    private String timezone;
    private List<Untranslated> untranslated = new ArrayList<>();
    /** The {@code ${…}} without a value in {@code properties}, left as they are. */
    private List<String> unresolved = new ArrayList<>();
    /** The jars and files cited by the workflow, absent from {@code libraries} and {@code files}. */
    private List<String> missing = new ArrayList<>();
    /** The actions of the workflow, and those translated into jobs. */
    private int actions;
    private int translatedActions;

    /** A graal object created, updated, or planned (dry run: without {@code id}). */
    @Data
    public static class Imported {
        private String name;
        private String type;
        private String id;
        private Boolean created;
        /** The original Oozie node. */
        private String node;
    }

    /** An Oozie element not translated, and why. */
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
