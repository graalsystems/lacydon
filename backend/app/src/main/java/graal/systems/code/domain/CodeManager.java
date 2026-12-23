package graal.systems.code.domain;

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

import graal.systems.code.StandardErrorCodes;
import graal.systems.code.adapter.InterpreterAdapter;
import graal.systems.code.adapter.LowCodeRunRepositoryAdapter;
import graal.systems.core.InternalAuthentication;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.code.port.CodeManagerInputPort;
import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.util.StreamUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

@Slf4j
@Service
public class CodeManager implements CodeManagerInputPort {

    private final List<InterpreterAdapter> interpreterAdapters;
    /** Absent when the module is mounted alone (its tests): {@link #downloadCodeForRun} then answers 404. */
    private final LowCodeRunRepositoryAdapter lowCodeRunRepositoryAdapter;

    public CodeManager(List<InterpreterAdapter> interpreterAdapters) {
        this(interpreterAdapters, null);
    }

    @Autowired
    public CodeManager(List<InterpreterAdapter> interpreterAdapters, @Nullable LowCodeRunRepositoryAdapter lowCodeRunRepositoryAdapter) {
        this.interpreterAdapters = interpreterAdapters;
        this.lowCodeRunRepositoryAdapter = lowCodeRunRepositoryAdapter;
    }

    @PostConstruct
    public void init() {
        log.info("Found {} interpreters", this.interpreterAdapters.size());
    }

    @Override
    public Mono<Boolean> verifyCode(Tenant tenant, String source, String destination, Flux<Blob> data) {
        InterpreterAdapter interpreterAdapter = this.interpreterAdapters.stream()
                .filter(e -> e.isSupported(tenant, source, destination))
                .findFirst()
                .orElseThrow(() -> StandardErrorCodes.LANGUAGE_CONFIGURATION_ERROR.wrapAsException(source, destination));

        Mono<InputStream> input = data
                .flatMap(Blob::toDataBuffer)
                .reduce(DataBuffer::write)
                .map(DataBuffer::asInputStream);

        return input
                .flatMap(r -> {
                    try {
                        String program = StreamUtils.copyToString(r, StandardCharsets.UTF_8);
                        log.debug("Verifying code from {} to {} ({} bytes)", source, destination, program.length());
                        return interpreterAdapter.isValid(program, source, destination);
                    } catch (IOException e) {
                        return Mono.error(e);
                    }
                });
    }

    /**
     * Fix of 2026-09-29 ({@code fix/lowcode-definition}): the definition no longer comes from the pod.
     * It was pasted into the command of the {@code low-code} init container, hence readable with
     * {@code kubectl get pod -o yaml} from {@code graal-run}. The pod only sends the reference of
     * its run; the job is re-read, and only ITS identity (that of the run token) obtains the code.
     */
    @Override
    public Mono<Blob> downloadCodeForRun(Tenant tenant, String source, String destination, String jobId, String runId) {
        InterpreterAdapter interpreterAdapter = this.interpreterAdapters.stream()
                .filter(e -> e.isSupported(tenant, source, destination))
                .findFirst()
                .orElseThrow(() -> StandardErrorCodes.LANGUAGE_CONFIGURATION_ERROR.wrapAsException(source, destination));
        if (this.lowCodeRunRepositoryAdapter == null) {
            return Mono.error(StandardErrorCodes.RUN_NOT_FOUND.wrapAsException(runId, jobId));
        }
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(a -> a instanceof InternalAuthentication ia ? String.valueOf(AbstractRbacService.principalIdOf(ia)) : "")
                .defaultIfEmpty("")
                .flatMap(caller -> this.lowCodeRunRepositoryAdapter.findLowCodeRun(tenant, jobId, runId)
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.RUN_NOT_FOUND.wrapAsException(runId, jobId)))
                        .flatMap(run -> {
                            // Review of 2026-09-30, point 4: "not your identity" and "not this language"
                            // answer EXACTLY like "unknown" — a caller does not learn that a
                            // run exists if it is not theirs.
                            if (run.identityId() == null || !run.identityId().equals(caller) || !destination.equals(run.mode())) {
                                return Mono.error(StandardErrorCodes.RUN_NOT_FOUND.wrapAsException(runId, jobId));
                            }
                            log.debug("Download code of run {} of job {} from {} to {}", runId, jobId, source, destination);
                            return interpreterAdapter.isValid(run.definition(), source, destination)
                                    .then(interpreterAdapter.translate(run.definition(), source, destination));
                        }));
    }

    @Override
    public Mono<Blob> downloadCode(Tenant tenant, String source, String destination, Flux<Blob> data) {

        InterpreterAdapter interpreterAdapter = this.interpreterAdapters.stream()
                .filter(e -> e.isSupported(tenant, source, destination))
                .findFirst()
                .orElseThrow(() -> StandardErrorCodes.LANGUAGE_CONFIGURATION_ERROR.wrapAsException(source, destination));

        Flux<DataBuffer> flux = data
                .flatMap(Blob::toDataBuffer);
        Mono<InputStream> input = flux
                .reduce(DataBuffer::write)
                .map(DataBuffer::asInputStream);

        return input
                .flatMap(r -> {
                    try {
                        String program = StreamUtils.copyToString(r, StandardCharsets.UTF_8);
                        log.debug("Download code from {} to {} ({} bytes)", source, destination, program.length());
                        return interpreterAdapter.isValid(program, source, destination)
                                .then(interpreterAdapter.translate(program, source, destination));
                    } catch (IOException e) {
                        return Mono.error(e);
                    }
                });
    }
}
