package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Session;
import graal.systems.system.SessionResult;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.CodeVerifierAdapter;
import graal.systems.system.adapter.KernelAdapter;
import graal.systems.system.adapter.SessionRepositoryAdapter;
import graal.systems.system.port.SessionManagerInputPort;
import graal.systems.system.port.WorkspaceActivityInputPort;
import graal.systems.system.port.WorkspaceManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Interactive sessions (ADR 0042 §5). A session is a live Jupyter kernel, carried by a WORKSPACE
 * of type {@code kernel}: its permissions (create, read, execute = open, delete), its quotas,
 * its NetworkPolicy and its stop on inactivity are those of the workspace (ADR 0028) — this manager
 * rewrites none of them. An executed cell counts as workspace activity.
 *
 * <p>The low-code DAG ({@code POST /sessions/{id}} in the legacy contract) is translated to pandas by the
 * low-code
 * engine then executed in the kernel: the interactive preview of a graph, without Zeppelin.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SessionManager implements SessionManagerInputPort {

    static final String TYPE = "kernel";
    static final int DEFAULT_TIMEOUT = 60;
    static final int DAG_TIMEOUT = 600;
    static final int MAX_CODE = 1024 * 1024;

    private final SessionRepositoryAdapter sessions;
    private final WorkspaceManagerInputPort workspaces;
    private final KernelAdapter kernel;
    private final ObjectProvider<CodeVerifierAdapter> code;
    private final ObjectProvider<WorkspaceActivityInputPort> activity;
    private final InstantFactory instantFactory;
    private final RbacService rbacService;

    @Override
    public Flux<Session> findSessions(Tenant tenant, boolean inactive, int expirationMinutes) {
        Instant limit = this.instantFactory.now().minus(Duration.ofMinutes(Math.max(0, expirationMinutes)));
        return this.sessions.findSessions(tenant)
                .filter(session -> !inactive || session.getLastTimeUsed() == null || session.getLastTimeUsed().isBefore(limit))
                .filterWhen(session -> readable(tenant, session).hasElement());
    }

    @Override
    public Mono<Session> createSession(Tenant tenant, String name, String infrastructureId, String instanceType, String projectId, String kernelName) {
        String kernelOrDefault = kernelName == null || kernelName.isBlank() ? "python3" : kernelName.trim();
        Workspace workspace = new Workspace();
        workspace.setType(TYPE);
        workspace.setName(name);
        workspace.setDescription("Interactive session (kernel " + kernelOrDefault + ")");
        workspace.setInfrastructureId(infrastructureId);
        workspace.setInstanceType(instanceType);
        workspace.setProjectId(projectId == null || projectId.isBlank() ? null : projectId.trim());
        // The permission to create a workspace (/workspace/create on the tenant) BEFORE any validation
        // (RightBeforeValidationTest); WorkspaceManager checks it again, with the attachment to the project.
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.WORKSPACE_CREATE, Mono.defer(() -> {
                    if (name == null || name.isBlank() || name.length() > 128) {
                        return Mono.error(StandardErrorCodes.SESSION_INVALID.wrapAsException("workspace_name is required (at most 128 characters)"));
                    }
                    if (!kernelOrDefault.matches("[A-Za-z0-9._-]{1,64}")) {
                        return Mono.error(StandardErrorCodes.SESSION_INVALID.wrapAsException("invalid kernel name"));
                    }
                    return this.workspaces.createWorkspace(tenant, workspace);
                }))
                .flatMap(created -> {
                    Instant now = this.instantFactory.now();
                    Session session = new Session();
                    session.setId(UUID.randomUUID().toString());
                    session.setTenantId(tenant.getId());
                    session.setWorkspaceId(created.getId());
                    session.setProjectId(created.getProjectId());
                    session.setName(name.trim());
                    session.setKernel(kernelOrDefault);
                    session.setOwner(created.getOwner());
                    session.setCreated(now);
                    session.setLastTimeUsed(now);
                    session.setStatus("starting");
                    return this.sessions.createSession(tenant, session);
                });
    }

    @Override
    public Mono<Session> findSession(Tenant tenant, String id) {
        return this.sessions.findSessionById(tenant, id)
                .flatMap(session -> readable(tenant, session)
                        .flatMap(readable -> this.workspaces.findWorkspaceById(tenant, session.getWorkspaceId())
                                .map(Workspace::getStatus)
                                // The permission is already checked (readWorkspace): an unreadable status (unreachable
                                // cluster, infrastructure not readable by the caller) is not a refusal.
                                .onErrorReturn("unknown")
                                .defaultIfEmpty("unknown")
                                .map(status -> {
                                    session.setStatus(status);
                                    return session;
                                })));
    }

    @Override
    public Mono<SessionResult> runCell(Tenant tenant, String id, String source, Integer timeoutSeconds) {
        return opened(tenant, id).flatMap(opened -> {
            if (source == null) {
                return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("code"));
            }
            if (source.length() > MAX_CODE) {
                return Mono.error(StandardErrorCodes.SESSION_INVALID.wrapAsException("a cell is limited to %d characters".formatted(MAX_CODE)));
            }
            int timeout = timeoutSeconds == null ? DEFAULT_TIMEOUT : timeoutSeconds;
            if (timeout < 1 || timeout > 3600) {
                return Mono.error(StandardErrorCodes.SESSION_INVALID.wrapAsException("timeout_seconds must be between 1 and 3600"));
            }
            return execute(tenant, opened, source, timeout);
        });
    }

    @Override
    public Mono<SessionResult> runDag(Tenant tenant, String id, String dag) {
        return opened(tenant, id).flatMap(opened -> {
            CodeVerifierAdapter generator = this.code.getIfAvailable();
            if (generator == null) {
                return Mono.error(new graal.systems.core.FeatureDisabledException("lowcode-code"));
            }
            return generator.generate(tenant, "pandas", dag)
                    .map(SessionManager::mainCode)
                    .flatMap(program -> execute(tenant, opened, program, DAG_TIMEOUT).map(result -> {
                        result.setCode(program);
                        return result;
                    }));
        });
    }

    @Override
    public Mono<Session> deleteSession(Tenant tenant, String id) {
        return this.sessions.findSessionById(tenant, id)
                .flatMap(session -> readable(tenant, session)
                        .flatMap(readable -> this.workspaces.deleteWorkspaceById(tenant, session.getWorkspaceId())
                                .then(this.sessions.deleteSession(tenant, id))
                                .thenReturn(session)));
    }

    /**
     * The session to execute: its workspace OPENED ({@code /workspace/edit}, or {@code /project/edit}). Unreadable:
     * empty (404).
     */
    private Mono<Opened> opened(Tenant tenant, String id) {
        return this.sessions.findSessionById(tenant, id)
                .flatMap(session -> readable(tenant, session)
                        .flatMap(readable -> this.workspaces.openWorkspace(tenant, session.getWorkspaceId()))
                        .map(workspace -> new Opened(session, workspace)));
    }

    /**
     * The session's workspace, if it is READABLE: a read refusal returns empty (404, no oracle), like a
     * session of another tenant. Readable without being openable: the refusal to open remains a 403.
     */
    private Mono<Workspace> readable(Tenant tenant, Session session) {
        return this.workspaces.readWorkspace(tenant, session.getWorkspaceId())
                .onErrorResume(SessionManager::denied, e -> Mono.empty());
    }

    static boolean denied(Throwable e) {
        return e instanceof graal.systems.core.InternalException internal && internal.getError() != null
                && "UNAUTHORIZED".equals(internal.getError().getCode());
    }

    record Opened(Session session, Workspace workspace) {
    }

    private Mono<SessionResult> execute(Tenant tenant, Opened opened, String program, int timeout) {
        return this.kernel.execute(tenant, opened.workspace(), program, timeout)
                .flatMap(result -> this.sessions.touchSession(tenant, opened.session().getId(), this.instantFactory.now())
                        .then(touchWorkspace(tenant, opened.workspace()))
                        .thenReturn(result));
    }

    private Mono<Void> touchWorkspace(Tenant tenant, Workspace workspace) {
        WorkspaceActivityInputPort port = this.activity.getIfAvailable();
        return port == null ? Mono.empty() : port.touch(tenant.getId(), workspace.getId()).onErrorResume(e -> Mono.empty());
    }

    /** {@code src/code.py} of the low-code engine's archive (pandas). */
    static String mainCode(byte[] archive) {
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if ("src/code.py".equals(entry.getName())) {
                    return new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        throw StandardErrorCodes.SESSION_INVALID.wrapAsException("the low-code engine produced no src/code.py");
    }
}
