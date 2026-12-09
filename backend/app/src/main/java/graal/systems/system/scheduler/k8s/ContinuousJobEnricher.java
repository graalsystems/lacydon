package graal.systems.system.scheduler.k8s;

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

import graal.systems.system.DockerOptions;
import graal.systems.system.Job;
import graal.systems.system.Project;
import graal.systems.system.adapter.JobEnricher;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ContinuousJobEnricher implements JobEnricher {

    private final SecretManagerInputPort secretManagerInputPort;

    @Override
    public boolean isSupported(Tenant tenant) {
        return true;
    }

    @Override
    public Mono<Job> verifyAndPrepareForJob(Tenant tenant, Job job) {
        if (job.isContinuous()) {
            if (job.getOptions() instanceof DockerOptions options && StringUtils.isNotEmpty(options.getCredentials())) {
                Secret token = new Secret();
                token.setDescription("User's Docker registry credentials " + job.getName());
                token.setName("User's Docker registry credentials " + job.getName());
                token.setLabels(Map.of("job", job.getId(), "project", job.getProjectId()));
                String b64Token = Base64.getEncoder().encodeToString(options.getCredentials().getBytes(StandardCharsets.UTF_8));
                token.setData(b64Token);

                return this.secretManagerInputPort
                        .createSecret(tenant, token)
                        .flatMap(
                                t-> {
                                    options.setCredentials(t.getId());
                                    return Mono.just(job);
                                });
            }
        }
        return Mono.just(job);
    }
}
