package graal.systems.system.domain;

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

import graal.systems.system.Project;
import graal.systems.system.adapter.*;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.security.rbac.RbacService;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

@Slf4j
@ExtendWith(MockitoExtension.class)
public class ProjectManagerTests {
    @Mock
    private ProjectRepositoryAdapter projectRepositoryAdapter;

    @Mock
    private ProjectBlobStorageAdapter projectBlobStorageAdapter;
    @Mock
    private JobRepositoryAdapter jobRepositoryAdapter;
    @Mock
    private JobSchedulerAdapter jobSchedulerAdapter;
    @Mock
    private QuotaManagerInputPort quotaManagerInputPort;
    @Mock
    private RbacService rbacService;
    @Mock
    private ActivityRepositoryAdapter timelineRepositoryAdapter;
    private ProjectManager jobManager;

    private Tenant tenant;

    private Project project;

    @BeforeEach
    public void before() {
        Mockito.reset(this.jobRepositoryAdapter, this.jobSchedulerAdapter, this.projectRepositoryAdapter);
        this.jobManager = new ProjectManager(this.jobRepositoryAdapter, this.projectRepositoryAdapter, new DefaultInstantFactory(), null, null, null, this.quotaManagerInputPort, this.projectBlobStorageAdapter, this.rbacService, this.timelineRepositoryAdapter, null);
        this.tenant = new Tenant();
        this.project = new Project();
    }

    @AfterEach
    public void after() {
        Mockito.verifyNoMoreInteractions(this.jobRepositoryAdapter, this.jobSchedulerAdapter);
    }

    @Test
    public void prepareBlob() throws IOException {

        // Given
        ByteBufferBlob input = new ByteBufferBlob();
        BlobMetadata metadata = new BlobMetadata();
        input.setMetadata(metadata);
        Resource resource = new ClassPathResource("raw.jpg");
        input.setData(DataBufferUtils.read(resource, DefaultDataBufferFactory.sharedInstance, 32 * 1024 * 1024));

        // When
        Blob result = ProjectManager.prepareBlob(Flux.just(input)).block();

        // Then
        Path tempFile = Files.createTempFile("result", ".jpg");
        log.debug("Writing to {}", tempFile);
        log.debug("metadata: {}", result.getMetadata());
        Flux<DataBuffer> dataBuffer = result.toDataBuffer();
        DataBufferUtils.write(dataBuffer.reduce(DataBuffer::write), tempFile).block();
    }
}
