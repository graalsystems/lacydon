package graal.systems.system.api;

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

import org.springframework.http.MediaType;

public interface Constants {

    String API = "/api";
    String V1 = API + "/v1";
    MediaType DATA_PATCH = MediaType.parseMediaType("application/json-patch+json;charset=UTF-8");

    MediaType DATA_STYLE = MediaType.parseMediaType("application/vnd.graal.systems.v1.style+json;charset=UTF-8");
    MediaType DATA_SERVICES = MediaType.parseMediaType("application/vnd.graal.systems.v1.services+json;charset=UTF-8");
    MediaType DATA_INFRASTRUCTURE = MediaType.parseMediaType("application/vnd.graal.systems.v1.infrastructure+json;charset=UTF-8");
    MediaType DATA_ENDPOINT = MediaType.parseMediaType("application/vnd.graal.systems.v1.endpoint+json;charset=UTF-8");
    MediaType DATA_WORKSPACE = MediaType.parseMediaType("application/vnd.graal.systems.v1.workspace+json;charset=UTF-8");
    MediaType DATA_GRAPH = MediaType.parseMediaType("application/vnd.graal.systems.v1.graph+json;charset=UTF-8");
    MediaType DATA_DATAWAREHOUSE = MediaType.parseMediaType("application/vnd.graal.systems.v1.datawarehouse+json;charset=UTF-8");
    MediaType DATA_CHANGE = MediaType.parseMediaType("application/vnd.graal.systems.v1.change+json;charset=UTF-8");
    MediaType DATA_TABLE = MediaType.parseMediaType("application/vnd.graal.systems.v1.table+json;charset=UTF-8");
    /** {@code POST /datawarehouses/{id}/queries} (ADR 0020 §5) : la requête ET sa page de résultat. */
    MediaType DATA_QUERY = MediaType.parseMediaType("application/vnd.graal.systems.v1.query+json;charset=UTF-8");
    MediaType DATA_WORKFLOW = MediaType.parseMediaType("application/vnd.graal.systems.v1.workflow+json;charset=UTF-8");
    MediaType DATA_WORKFLOW_RUN = MediaType.parseMediaType("application/vnd.graal.systems.v1.workflowrun+json;charset=UTF-8");
    MediaType DATA_RUNSTATS = MediaType.parseMediaType("application/vnd.graal.systems.v1.stats+json;charset=UTF-8");
    MediaType DATA_LOG = MediaType.parseMediaType("application/vnd.graal.systems.v1.log+json;charset=UTF-8");
    MediaType DATA_ERROR = MediaType.parseMediaType("application/vnd.graal.systems.v1.error+json;charset=UTF-8");
    MediaType DATA_DEVICE = MediaType.parseMediaType("application/vnd.graal.systems.v1.device+json;charset=UTF-8");
    MediaType DATA_ENROLLMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.enrollment+json;charset=UTF-8");
    MediaType DATA_JOB = MediaType.parseMediaType("application/vnd.graal.systems.v1.job+json;charset=UTF-8");
    MediaType DATA_DOCUMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.document+json;charset=UTF-8");
    MediaType DATA_JOB_RUN = MediaType.parseMediaType("application/vnd.graal.systems.v1.jobrun+json;charset=UTF-8");
    MediaType DATA_RUN_WITH_JOB = MediaType.parseMediaType("application/vnd.graal.systems.v1.jobrun-with-job+json;charset=UTF-8");
    MediaType DATA_BRIDGE = MediaType.parseMediaType("application/vnd.graal.systems.v1.bridge+json;charset=UTF-8");
    // Lot L07 (2026-10-10)
    MediaType DATA_CONNECTION = MediaType.parseMediaType("application/vnd.graal.systems.v1.connection+json;charset=UTF-8");
    MediaType DATA_CONNECTION_TEST = MediaType.parseMediaType("application/vnd.graal.systems.v1.connection-test+json;charset=UTF-8");
    MediaType DATA_STREAM_INSPECTION = MediaType.parseMediaType("application/vnd.graal.systems.v1.stream-inspection+json;charset=UTF-8");
    MediaType DATA_CONNECTION_INSPECTION = MediaType.parseMediaType("application/vnd.graal.systems.v1.connection-inspection+json;charset=UTF-8");
    // ADR 0114, lot K2 (2026-11-25) : les realms Kerberos du locataire et les identités Kerberos d'un projet.
    MediaType DATA_KERBEROS_REALM = MediaType.parseMediaType("application/vnd.graal.systems.v1.kerberos-realm+json;charset=UTF-8");
    MediaType DATA_KERBEROS_IDENTITY = MediaType.parseMediaType("application/vnd.graal.systems.v1.kerberos-identity+json;charset=UTF-8");
    MediaType DATA_LINEAGE = MediaType.parseMediaType("application/vnd.graal.systems.v1.lineage+json;charset=UTF-8");
    MediaType DATA_QUALITY = MediaType.parseMediaType("application/vnd.graal.systems.v1.quality+json;charset=UTF-8");
    MediaType DATA_PREVIEW = MediaType.parseMediaType("application/vnd.graal.systems.v1.preview+json;charset=UTF-8");
    MediaType DATA_EVENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.event+json;charset=UTF-8");
    MediaType DATA_RUNTIME = MediaType.parseMediaType("application/vnd.graal.systems.v1.runtime+json;charset=UTF-8");
    MediaType DATA_RUNTIMEVERSION = MediaType.parseMediaType("application/vnd.graal.systems.v1.runtimeversion+json;charset=UTF-8");
    MediaType DATA_MODEL = MediaType.parseMediaType("application/vnd.graal.systems.v1.model+json;charset=UTF-8");
    MediaType DATA_MODELVERSION = MediaType.parseMediaType("application/vnd.graal.systems.v1.modelversion+json;charset=UTF-8");
    MediaType DATA_DEPENDENCIES = MediaType.parseMediaType("application/vnd.graal.systems.v1.dependency+json;charset=UTF-8");
    MediaType DATA_AUTHENTICATION = MediaType.parseMediaType("application/vnd.graal.systems.v1.auth+json;charset=UTF-8");
    MediaType DATA_PROJECT = MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json;charset=UTF-8");
    MediaType DATA_BLOBMETADATA = MediaType.parseMediaType("application/vnd.graal.systems.v1.blobmetadata+json;charset=UTF-8");
    MediaType DATA_INSTANCE_TYPE = MediaType.parseMediaType("application/vnd.graal.systems.v1.instance-type+json;charset=UTF-8");
    MediaType DATA_RESULT = MediaType.parseMediaType("application/vnd.graal.systems.v1.result+json;charset=UTF-8");
    MediaType DATA_SEARCH_HISTORY = MediaType.parseMediaType("application/vnd.graal.systems.v1.searchhistory+json;charset=UTF-8");
    MediaType DATA_SECRET = MediaType.parseMediaType("application/vnd.graal.systems.v1.secret+json;charset=UTF-8");
    MediaType DATA_ENV = MediaType.parseMediaType("application/vnd.graal.systems.v1.env+json;charset=UTF-8");
    MediaType DATA_CAPACITY = MediaType.parseMediaType("application/vnd.graal.systems.v1.capacity+json;charset=UTF-8");
    MediaType DATA_ACTION = MediaType.parseMediaType("application/vnd.graal.systems.v1.action+json;charset=UTF-8");
    MediaType DATA_BUILD = MediaType.parseMediaType("application/vnd.graal.systems.v1.build+json;charset=UTF-8");
    MediaType DATA_QUOTA = MediaType.parseMediaType("application/vnd.graal.systems.v1.quota+json;charset=UTF-8");
    MediaType DATA_FILE = MediaType.parseMediaType("application/vnd.graal.systems.v1.file+json;charset=UTF-8");
    MediaType DATA_BUCKET = MediaType.parseMediaType("application/vnd.graal.systems.v1.bucket+json;charset=UTF-8");
    MediaType DATA_STREAM = MediaType.parseMediaType("application/vnd.graal.systems.v1.stream+json;charset=UTF-8");
    MediaType DATA_EXPERIMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.experiment+json;charset=UTF-8");
    MediaType DATA_EXPERIMENTRUN = MediaType.parseMediaType("application/vnd.graal.systems.v1.experimentrun+json;charset=UTF-8");
    MediaType DATA_RUN_METRIC = MediaType.parseMediaType("application/vnd.graal.systems.v1.runmetric+json;charset=UTF-8");
    MediaType DATA_RUN_PARAM = MediaType.parseMediaType("application/vnd.graal.systems.v1.runparam+json;charset=UTF-8");
}
