package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import graal.systems.system.OozieImportReport;

import java.util.List;
import java.util.Map;

/** The contract names of the Oozie import (ADR 0105, lot H5). */
public final class OozieImportMixins {

    private OozieImportMixins() {
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public abstract static class Request {
        @JsonProperty("workflow_xml")
        private String workflowXml;
        @JsonProperty("coordinator_xml")
        private String coordinatorXml;
        @JsonProperty("bundle_xml")
        private String bundleXml;
        @JsonProperty("properties")
        private Map<String, String> properties;
        @JsonProperty("files")
        private Map<String, String> files;
        @JsonProperty("libraries")
        private Map<String, String> libraries;
        @JsonProperty("path_rewrites")
        private Map<String, String> pathRewrites;
        @JsonProperty("name_prefix")
        private String namePrefix;
        @JsonProperty("instance_type")
        private String instanceType;
        @JsonProperty("identity_id")
        private String identityId;
        @JsonProperty("dry_run")
        private Boolean dryRun;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public abstract static class Report {
        @JsonProperty("dry_run")
        private boolean dryRun;
        @JsonProperty("workflow")
        private OozieImportReport.Imported workflow;
        @JsonProperty("jobs")
        private List<OozieImportReport.Imported> jobs;
        @JsonProperty("schedule")
        private String schedule;
        @JsonProperty("timezone")
        private String timezone;
        @JsonProperty("untranslated")
        private List<OozieImportReport.Untranslated> untranslated;
        @JsonProperty("unresolved")
        private List<String> unresolved;
        @JsonProperty("missing")
        private List<String> missing;
        @JsonProperty("actions")
        private int actions;
        @JsonProperty("translated_actions")
        private int translatedActions;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public abstract static class Imported {
        @JsonProperty("name")
        private String name;
        @JsonProperty("type")
        private String type;
        @JsonProperty("id")
        private String id;
        @JsonProperty("created")
        private Boolean created;
        @JsonProperty("node")
        private String node;
    }

    public abstract static class Untranslated {
        @JsonProperty("node")
        private String node;
        @JsonProperty("type")
        private String type;
        @JsonProperty("reason")
        private String reason;
    }
}
